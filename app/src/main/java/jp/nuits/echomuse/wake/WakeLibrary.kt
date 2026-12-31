package jp.nuits.echomuse.wake

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val MIN_SPEAKER_CLIPS = 5
internal const val MIN_HOUSEHOLD_SOUNDS = 3

private fun JSONArray.strings() = List(length()) { getString(it) }

internal data class Speaker(val number: Int, val alias: String = "", val clips: List<String> = emptyList())

private fun numbered(number: Int, name: String) = "#${number.toString().padStart(2, '0')} · $name"

internal data class Candidate(
    val modelNumber: Int,
    val name: String,
    val model: FamilyModel,
    val aliases: Map<Int, String>,
)

/** One wake word and its examples. Household sounds are shared by the entire library. */
internal data class WakeProfile(
    val number: Int,
    val name: String,
    val nextMember: Int = 1,
    val speakers: List<Speaker> = emptyList(),
    val similarPhrases: List<String> = emptyList(),
    val model: FamilyModel? = null,
    val threshold: Int = 85,
) {
    fun addSpeaker() = copy(nextMember = nextMember + 1, speakers = speakers + Speaker(nextMember))

    fun memberLabel(member: Speaker, default: (Int) -> String): String {
        fun label(s: Speaker) = s.alias.ifBlank { default(s.number) }
        val name = label(member)
        return if (speakers.any { it.number != member.number && label(it) == name }) {
            numbered(member.number, name)
        } else name
    }

    fun changeClips(member: Int, update: (List<String>) -> List<String>) =
        copy(speakers = speakers.map { if (it.number == member) it.copy(clips = update(it.clips)) else it })

    private fun examples() = JSONObject()
        .put("modelNumber", number)
        .put("name", name)
        .put("speakers", JSONArray(speakers.map {
            JSONObject().put("number", it.number).put("alias", it.alias).put("clips", JSONArray(it.clips))
        }))
        .put("similarPhrases", JSONArray(similarPhrases))

    fun trainingData(householdSounds: List<String>) = examples()
        .put("extractor", EXTRACTOR).put("householdSounds", JSONArray(householdSounds))

    fun candidate(json: JSONObject): Candidate {
        require(json.opt("modelNumber") == number)
        val newName = json.opt("name")
        require(newName is String && newName.isNotBlank())
        val aliases = json.getJSONObject("aliases")
        require(aliases.length() == speakers.size)
        return Candidate(number, newName.checkedLabel(), FamilyModel.parse(json), speakers.associate {
            val alias = aliases.opt(it.number.toString())
            require(alias is String)
            it.number to alias.checkedLabel()
        })
    }

    fun json(): JSONObject = examples().put("nextMember", nextMember)
        .put("model", model?.json()).put("threshold", threshold)

    companion object {
        fun parse(json: JSONObject): WakeProfile {
            val rows = json.getJSONArray("speakers")
            return WakeProfile(
                json.getInt("modelNumber"), json.getString("name"), json.getInt("nextMember"),
                List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    Speaker(row.getInt("number"), row.getString("alias"), row.getJSONArray("clips").strings())
                },
                json.getJSONArray("similarPhrases").strings(),
                json.optJSONObject("model")?.let(FamilyModel::parse),
                json.getInt("threshold"),
            )
        }
    }
}

internal data class WakeLibrary(
    val nextModel: Int = 1,
    val profiles: List<WakeProfile> = emptyList(),
    val activeNumber: Int? = null, // null selects the built-in Hey Muse detector.
    val householdSounds: List<String> = emptyList(),
) {
    fun profile(number: Int) = profiles.first { it.number == number }
    val active get() = activeNumber?.let(::profile)

    fun modelLabel(number: Int, standard: String, name: String = profile(number).name): String =
        if (name == standard || profiles.any { it.number != number && it.name == name }) numbered(number, name)
        else name

    fun canTrain(profile: WakeProfile) = householdSounds.size >= MIN_HOUSEHOLD_SOUNDS &&
        profile.speakers.isNotEmpty() && profile.speakers.all { it.clips.size >= MIN_SPEAKER_CLIPS }

    fun addModel(name: String) = copy(
        nextModel = nextModel + 1,
        profiles = profiles + WakeProfile(nextModel, name),
    )

    fun removeModel(number: Int) = copy(
        profiles = profiles.filterNot { it.number == number },
        activeNumber = activeNumber?.takeUnless { it == number },
    )

    fun select(number: Int?): WakeLibrary {
        require(number == null || profile(number).model != null)
        return copy(activeNumber = number)
    }

    fun update(number: Int, change: (WakeProfile) -> WakeProfile) = copy(
        profiles = profiles.map { if (it.number == number) change(it) else it },
    )

    fun applyCandidate(candidate: Candidate, cutoff: Int) = update(candidate.modelNumber) { profile ->
        profile.copy(
            name = candidate.name,
            speakers = profile.speakers.map { it.copy(alias = candidate.aliases.getValue(it.number)) },
            model = candidate.model,
            threshold = cutoff,
        )
    }.select(candidate.modelNumber)

    fun json(): JSONObject = JSONObject().put("nextModel", nextModel).put("activeNumber", activeNumber)
        .put("extractor", EXTRACTOR).put("householdSounds", JSONArray(householdSounds))
        .put("profiles", JSONArray(profiles.map { it.json() }))

    companion object {
        fun parse(json: JSONObject): WakeLibrary {
            require(json.getString("extractor") == EXTRACTOR)
            val rows = json.getJSONArray("profiles")
            return WakeLibrary(
                json.getInt("nextModel"),
                List(rows.length()) { WakeProfile.parse(rows.getJSONObject(it)) },
                if (json.has("activeNumber")) json.getInt("activeNumber") else null,
                json.getJSONArray("householdSounds").strings(),
            ).also { library ->
                val profiles = library.profiles
                require(profiles.map { it.number }.distinct().size == profiles.size)
                require(library.nextModel > 0 && profiles.all { it.number in 1 until library.nextModel })
                require(library.activeNumber == null || profiles.any { it.number == library.activeNumber && it.model != null })
                for (profile in profiles) {
                    require(profile.threshold in 5..99 && profile.nextMember > 0)
                    require(profile.speakers.all { it.number in 1 until profile.nextMember })
                    require(profile.speakers.map { it.number }.distinct().size == profile.speakers.size)
                }
            }
        }
    }
}

// Outside the gadget state directory. A transfer has no effect until Apply replaces this file.
internal class WakeStore(private val file: File) {
    // An unreadable file must never be treated as a new, writable library.
    @Volatile private var loaded: WakeLibrary? = try {
        if (Files.notExists(file.toPath())) WakeLibrary() else WakeLibrary.parse(JSONObject(file.readText()))
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    val loadFailed get() = loaded == null
    val library get() = checkNotNull(loaded)

    @Synchronized
    fun update(change: (WakeLibrary) -> WakeLibrary) {
        write(change(library))
    }

    @Synchronized
    fun resetUnreadable() {
        check(loadFailed)
        write(WakeLibrary())
    }

    private fun write(next: WakeLibrary) {
        val temp = File(file.parentFile, file.name + ".new")
        try {
            temp.writeText(next.json().toString())
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            loaded = next
        } finally {
            temp.delete()
        }
    }
}
