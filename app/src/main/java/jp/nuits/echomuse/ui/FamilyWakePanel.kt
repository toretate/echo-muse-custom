package jp.nuits.echomuse.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.FamilyChecks
import jp.nuits.echomuse.service.WakeTest
import jp.nuits.echomuse.wake.Candidate
import jp.nuits.echomuse.wake.LocalEndpoint
import jp.nuits.echomuse.wake.MIN_HOUSEHOLD_SOUNDS
import jp.nuits.echomuse.wake.MIN_SPEAKER_CLIPS
import jp.nuits.echomuse.wake.Speaker
import jp.nuits.echomuse.wake.TrainingEvent
import jp.nuits.echomuse.wake.TrainingServer
import jp.nuits.echomuse.wake.WakeLibrary
import jp.nuits.echomuse.wake.WakeProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.util.Locale

/** The settings overlay uses the same fixed 960 x 480 panel as the clock. */
@android.annotation.SuppressLint("ViewConstructor") // Only instantiated by MainActivity, never from XML.
internal class FamilyWakePanel(context: Context, private val scope: CoroutineScope) : FrameLayout(context) {
    private val runtime = EchoMuseRuntime
    private val family get() = runtime.familyWake
    private val library get() = family.store.library
    // Browsing an existing model or recording a new one must not change the detector.
    private var editingNumber: Int? = null
    private val editingProfile get() = library.profile(checkNotNull(editingNumber))
    private val mint = 0xFF9AF4E3.toInt()
    private val muted = 0xFFD6E4F9.toInt()
    private var server: TrainingServer? = null
    private var operation: Job? = null
    private var dialog: AlertDialog? = null
    private var back: () -> Unit = ::exit
    private var testUpdate: ((WakeTest?) -> Unit)? = null

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF0B1123.toInt())
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun notice(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()
    private fun panelColor(color: Int) = GradientDrawable().apply { cornerRadius = 22f; setColor(color) }
    private fun put(v: View, x: Int, y: Int, w: Int, h: Int) =
        addView(v, LayoutParams(w, h).apply { leftMargin = x; topMargin = y })

    private fun caption(value: String, size: Int, x: Int, y: Int, w: Int, h: Int,
                        color: Int = Color.WHITE, left: Boolean = false) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
        includeFontPadding = false
        gravity = if (left) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        setTextColor(color)
        if (size >= 24) typeface = Typeface.DEFAULT_BOLD
        maxLines = if (h > size * 2.6) 3 else 1
        ellipsize = TextUtils.TruncateAt.END
        put(this, x, y, w, h)
    }

    private fun button(title: String, x: Int, y: Int, w: Int, primary: Boolean = false,
                       click: () -> Unit) = caption(title, 21, x, y, w, 56).apply {
        typeface = Typeface.DEFAULT_BOLD
        background = panelColor(if (primary) mint else 0xFF394E71.toInt())
        if (primary) setTextColor(0xFF072E36.toInt())
        setPadding(12, 0, 12, 0)
        setOnClickListener { click() }
    }

    private fun View.enable(ready: Boolean) {
        isEnabled = ready
        alpha = if (ready) 1f else 0.43f
    }

    private fun page(title: String, previous: () -> Unit) {
        testUpdate = null
        back = previous
        removeAllViews()
        button("", 32, 12, 60) { goBack() }.apply {
            contentDescription = text(R.string.tune_back)
            val icon = context.getDrawable(R.drawable.ic_back)!!.mutate()
            icon.setTint(Color.WHITE)
            icon.setBounds(0, 0, 34, 34)
            setCompoundDrawables(icon, null, null, null)
        }
        caption(title, 29, 112, 10, 568, 60, left = true)
    }

    fun open(adjust: Boolean = false) {
        visibility = VISIBLE
        if (!runtime.beginWakeTuning()) {
            visibility = GONE
            notice(R.string.tune_unavailable)
            return
        }
        if (family.store.loadFailed) return recovery()
        editingNumber = library.activeNumber
        if (adjust && editingNumber != null) test(null) else list()
    }

    fun render(request: WakeTest?) { testUpdate?.invoke(request) }
    fun goBack() = back()

    fun exit() {
        if (visibility != VISIBLE) return
        visibility = GONE
        testUpdate = null
        dialog?.dismiss()
        operation?.cancel()
        stopServer()
        runtime.clearFamilyTest()
        runtime.endWakeTuning()
        removeAllViews()
    }

    private fun confirm(message: String, action: () -> Unit) {
        dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage(message)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.wake_delete) { _, _ -> action() }
            .show()
    }

    private fun recovery() {
        page(text(R.string.wake_manage), ::exit)
        caption(text(R.string.wake_data_error), 30, 72, 102, 816, 68, mint)
        caption(text(R.string.wake_data_help), 23, 72, 176, 816, 132)
        button(text(R.string.dialog_cancel), 160, 356, 294, true, ::exit)
        button(text(R.string.wake_reset), 506, 356, 294) {
            confirm(text(R.string.wake_reset_confirm)) {
                persist(family.store::resetUnreadable, ::exit)
            }
        }
    }

    private fun save(change: (WakeLibrary) -> WakeLibrary, done: () -> Unit) =
        persist({ family.store.update(change) }, done)

    private fun persist(write: () -> Unit, done: () -> Unit) {
        if (visibility != VISIBLE) return
        testUpdate = null
        back = {}
        removeAllViews()
        caption("…", 36, 0, 160, 960, 120, mint)
        operation = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    write()
                    runtime.refreshFamilySettings()
                }
                done()
            } catch (_: IOException) {
                notice(R.string.wake_save_failed)
                if (family.store.loadFailed) recovery() else list()
            }
        }
    }

    private fun Speaker.label() = editingProfile.memberLabel(this) { text(R.string.wake_member, it) }
    private fun WakeProfile.label(displayName: String = name) =
        library.modelLabel(number, text(R.string.wake_default), displayName)

    private fun saveProfile(change: (WakeProfile) -> WakeProfile, done: () -> Unit) {
        val number = checkNotNull(editingNumber)
        save({ it.update(number, change) }, done)
    }

    private fun rows(x: Int, y: Int, w: Int, h: Int, selected: Int = 0): LinearLayout {
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(rows); isScrollbarFadingEnabled = false }
        put(scroll, x, y, w, h)
        if (selected > 0) scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            scroll.scrollTo(0, rows.getChildAt(selected).bottom - h)
        }
        return rows
    }

    private fun LinearLayout.row(label: String, detail: String, selected: Boolean = false, click: () -> Unit) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = panelColor(if (selected) mint else 0xFF243757.toInt())
            setPadding(18, 0, 18, 0)
            setOnClickListener { click() }
        }
        fun cell(value: String, color: Int, size: Float) = TextView(context).apply {
            text = value
            setTextColor(if (selected) 0xFF072E36.toInt() else color)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (selected) typeface = Typeface.DEFAULT_BOLD
        }
        row.addView(cell(label, Color.WHITE, 21f), LinearLayout.LayoutParams(0, -2, 1f))
        if (detail.isNotEmpty()) row.addView(cell(detail, mint, 18f).apply { setPadding(8, 0, 0, 0) })
        addView(row, LinearLayout.LayoutParams(-1, 52).apply { bottomMargin = 5 })
    }

    private fun list() {
        stopServer()
        page(text(R.string.wake_manage), ::exit)
        runtime.clearFamilyTest()
        val all = library
        val selected = editingNumber
        val data = selected?.let(all::profile)
        val standard = text(R.string.wake_default)
        button(text(R.string.wake_add_model), 388, 12, 252, all.profiles.isEmpty()) {
            val name = text(R.string.wake_model, all.nextModel)
            save({ it.addModel(name) }) {
                editingNumber = all.nextModel
                list()
            }
        }
        button(text(R.string.wake_add), 654, 12, 282, data?.speakers?.isEmpty() == true) {
            if (data != null) saveProfile(WakeProfile::addSpeaker) { samples(Samples.Member(data.nextMember)) }
        }.enable(data != null)

        caption(text(R.string.wake_current, all.active?.label() ?: standard), 21, 30, 81, 342, 46, mint, true)
        val index = all.profiles.indexOfFirst { it.number == selected } + 1
        val models = rows(24, 134, 350, 171, index)
        models.row(standard, "", selected == null) {
            editingNumber = null
            list()
        }
        for (profile in all.profiles) {
            val detail = if (profile.model == null) text(R.string.wake_untrained) else ""
            models.row(profile.label(), detail, selected == profile.number) {
                editingNumber = profile.number
                list()
            }
        }
        val canUse = selected != all.activeNumber && (data == null || data.model != null)
        button(text(R.string.wake_use), 24, 323, 156, canUse) {
            save({ it.select(selected) }, ::list)
        }.enable(canUse)
        button(text(R.string.wake_remove_model), 192, 323, 182) {
            if (data != null) {
                val message = if (selected == all.activeNumber) R.string.wake_remove_active_confirm
                    else R.string.wake_remove_model_confirm
                confirm(text(message, data.label())) {
                    save({ it.removeModel(data.number) }) {
                        editingNumber = library.activeNumber
                        list()
                    }
                }
            }
        }.enable(data != null)
        button(text(R.string.wake_sounds_count, all.householdSounds.size), 400, 323, if (data == null) 536 else 254) {
            samples(Samples.Household)
        }
        if (data == null) {
            val empty = all.profiles.isEmpty()
            caption(text(if (empty) R.string.wake_none else R.string.wake_choose), 26, 396, 136, 540, 80, mint)
            caption(text(if (empty) R.string.wake_add_help else R.string.wake_choose_help), 21, 404, 222, 524, 106, muted)
            return
        }
        val members = rows(400, 84, 536, 230)
        if (data.speakers.isEmpty()) {
            caption(text(R.string.wake_register, data.label()), 26, 400, 124, 536, 60, mint)
            caption(text(R.string.wake_empty), 20, 400, 182, 536, 78, muted)
        }
        for (member in data.speakers) {
            members.row(member.label(), text(R.string.wake_clips, member.clips.size) + "   ›") {
                samples(Samples.Member(member.number))
            }
        }
        button(text(R.string.wake_similar_count, data.similarPhrases.size), 666, 323, 270) {
            samples(Samples.Similar)
        }
        caption(text(R.string.wake_requirements), 18, 36, 388, 606, 80, muted, true)
        button(text(R.string.wake_train), 660, 399, 276, !canUse, ::connect).enable(all.canTrain(data))
    }

    private sealed class Samples(val goal: Int) {
        class Member(val number: Int) : Samples(MIN_SPEAKER_CLIPS)
        object Household : Samples(MIN_HOUSEHOLD_SOUNDS)
        object Similar : Samples(0)
    }

    private fun samples(target: Samples) {
        val (name, clips) = when (target) {
            is Samples.Member -> editingProfile.speakers.first { it.number == target.number }.let { it.label() to it.clips }
            Samples.Household -> text(R.string.wake_sounds) to library.householdSounds
            Samples.Similar -> text(R.string.wake_similar) to editingProfile.similarPhrases
        }
        fun changeClips(change: (List<String>) -> List<String>, done: () -> Unit) {
            when (target) {
                is Samples.Member -> saveProfile({ it.changeClips(target.number, change) }, done)
                Samples.Household -> save({ it.copy(householdSounds = change(it.householdSounds)) }, done)
                Samples.Similar -> saveProfile({ it.copy(similarPhrases = change(it.similarPhrases)) }, done)
            }
        }
        val member = target is Samples.Member
        val shared = target == Samples.Household
        val goal = target.goal
        page(if (shared) name else "$name  ·  ${editingProfile.label()}", ::list)
        val remove = if (member) R.string.wake_remove_member else R.string.wake_clear
        button(text(remove), 700, 12, 236) {
            val message = if (shared) text(R.string.wake_clear_sounds_confirm) else text(R.string.wake_remove_confirm, name)
            confirm(message) {
                if (target is Samples.Member) {
                    saveProfile({ data -> data.copy(speakers = data.speakers.filterNot { it.number == target.number }) }, ::list)
                } else changeClips({ emptyList() }, ::list)
            }
        }.enable(member || clips.isNotEmpty())
        val intro = when (target) {
            is Samples.Member -> if (clips.isEmpty()) R.string.wake_intro else R.string.wake_vary
            Samples.Household -> R.string.wake_sounds_intro
            Samples.Similar -> R.string.wake_similar_intro
        }
        caption(text(intro), 23, 80, 88, 800, 94, muted)
        val progress = if (goal > 0 && clips.size <= goal) text(R.string.wake_examples, clips.size, goal)
            else text(R.string.wake_clips, clips.size)
        caption(progress, 42, 100, 178, 760, 74, mint)
        for (i in 0 until goal) {
            val color = if (i < clips.size) mint else 0xFF394E71.toInt()
            put(View(context).apply { background = panelColor(color) },
                480 - goal * 38 + 4 + i * 76, 263, 68, 9)
        }
        val hint = when {
            target == Samples.Similar -> text(R.string.wake_similar_hint)
            clips.size >= goal -> text(R.string.wake_enough)
            else -> ""
        }
        val status = caption(hint, 22, 40, 292, 880, 72, mint)
        button(text(R.string.wake_undo), 40, 387, 242) {
            changeClips({ it.dropLast(1) }) { samples(target) }
        }.apply { enable(clips.isNotEmpty()) }
        val done = clips.size >= goal && clips.isNotEmpty()
        button(text(R.string.wake_finish), 682, 387, 238, done, ::list)
        val record = button(text(R.string.wake_record, if (member) 3 else 4), 302, 387, 360, !done) {
            // The first view is Back. Keep it usable to cancel a recording.
            for (i in 1 until childCount) getChildAt(i).takeIf { it.isClickable }?.enable(false)
            status.setText(R.string.wake_preparing)
            operation = scope.launch {
                val clip = try {
                    family.record(!member) {
                        launch {
                            status.setText(if (shared) R.string.wake_listening else R.string.wake_recording)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    notice(R.string.wake_stopped)
                    samples(target)
                    return@launch
                }
                changeClips({ it + clip }) { samples(target) }
            }
        }
        record.enable(clips.size < if (member) 8 else 20)
        back = {
            operation?.cancel()
            list()
        }
    }

    private fun wifi(): LocalEndpoint? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return null
        if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        val link = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress
        } ?: return null
        return LocalEndpoint(link.address as Inet4Address, link.prefixLength)
    }

    private fun stopServer() {
        val old = server
        server = null
        old?.close()
    }

    private fun connect() {
        val endpoint = wifi() ?: return notice(R.string.wake_wifi)
        lateinit var listener: TrainingServer
        val profile = editingProfile
        listener = TrainingServer(endpoint, profile, library.householdSounds, family.load) { event ->
            post { if (server === listener) handle(event) }
        }
        server = listener
        page(text(R.string.wake_connect, profile.label()), ::list)
        scope.launch {
            try {
                listener.serve()
            } catch (_: IOException) {
                if (server === listener) {
                    notice(R.string.wake_server_error)
                    list()
                }
            }
        }
    }

    private fun handle(event: TrainingEvent) {
        page(text(R.string.wake_connect, editingProfile.label()), ::list)
        when (event) {
            is TrainingEvent.Listening -> {
                caption(text(R.string.wake_open), 23, 48, 104, 864, 64)
                caption(event.url, 45, 20, 172, 920, 88, mint)
                caption(text(R.string.wake_trusted), 19, 96, 270, 768, 88, muted)
            }
            is TrainingEvent.Request -> {
                caption(text(R.string.wake_peer, event.peer), 25, 50, 96, 860, 68)
                caption(event.code.chunked(3).joinToString(" "), 52, 20, 170, 920, 94, mint)
                caption(text(R.string.wake_confirm), 21, 84, 268, 792, 92, muted)
                button(text(R.string.wake_deny), 204, 386, 262) { server?.decide(event, false) }
                button(text(R.string.wake_allow), 494, 386, 262, true) { server?.decide(event, true) }
                return
            }
            TrainingEvent.Connected -> {
                caption(text(R.string.wake_connected), 38, 56, 136, 848, 90, mint)
                caption(text(R.string.wake_wait), 23, 88, 232, 784, 100, muted)
            }
            is TrainingEvent.Received -> {
                stopServer()
                test(event.candidate)
                return
            }
            TrainingEvent.Expired -> {
                notice(R.string.wake_expired)
                list()
                return
            }
        }
        button(text(R.string.wake_close), 326, 386, 308, click = ::list)
    }

    private fun test(candidate: Candidate?) {
        val profile = editingProfile
        val model = candidate?.model ?: profile.model ?: return exit()
        val preview = candidate != null
        var checks = FamilyChecks(if (preview) model.threshold else profile.threshold)
        val cancel = if (preview) ::list else ::exit
        page(text(if (preview) R.string.wake_preview else R.string.settings_row_sensitivity), cancel)
        family.trial = model
        caption(profile.label(candidate?.name ?: profile.name), 26, 32, 83, 414, 54, mint)
        val call = button(text(R.string.wake_call_test), 32, 148, 250, true) {
            runtime.startWakeTest(checks.threshold, WakeTest.Kind.CALL)
        }
        val other = button(text(R.string.wake_other_test), 32, 220, 250) {
            runtime.startWakeTest(checks.threshold, WakeTest.Kind.OTHER)
        }
        val callStatus = caption("", 19, 285, 148, 170, 56)
        val otherStatus = caption("", 19, 285, 220, 170, 56)
        val info = caption("", 19, 32, 283, 422, 95, muted)
        val chart = WakeScoreChart(context)
        put(chart, 486, 116, 424, 132)
        val score = caption("", 19, 466, 248, 464, 46, muted)
        caption(text(R.string.tune_threshold), 20, 458, 303, 190, 56)
        val value = caption("", 24, 715, 302, 108, 56, mint)
        fun adjust(delta: Int) {
            checks = FamilyChecks((checks.threshold + delta).coerceIn(5, 99))
            runtime.clearWakeMeasurement()
            render(null)
        }
        val minus = button("−", 652, 302, 62) { adjust(-1) }
        val plus = button("+", 824, 302, 62) { adjust(1) }
        minus.contentDescription = text(R.string.tune_decrease)
        plus.contentDescription = text(R.string.tune_increase)
        caption(text(R.string.wake_test_duration), 18, 280, 389, 390, 56, muted)
        button(text(if (preview) R.string.wake_discard else R.string.dialog_cancel), 40, 389, 238, click = cancel)
        val apply = button(text(if (preview) R.string.wake_apply else R.string.tune_save), 682, 389, 238, true) {
            val cutoff = checks.threshold
            if (candidate != null) save({ it.applyCandidate(candidate, cutoff) }, ::exit)
            else saveProfile({ it.copy(threshold = cutoff) }, ::exit)
        }
        testUpdate = { trial ->
            val cutoff = checks.threshold
            checks.record(trial)
            val busy = trial?.running == true
            val preparing = busy && runtime.state.value.wakeTestSettling
            fun status(view: TextView, kind: WakeTest.Kind, result: WakeTest?) {
                val running = busy && trial?.kind == kind
                val ok = result?.passed == true
                view.setText(when {
                    running && preparing -> R.string.tune_preparing
                    running -> R.string.tune_testing
                    result == null -> R.string.wake_untested
                    result.failed -> R.string.wake_interrupted
                    ok -> R.string.wake_passed
                    result.detected -> R.string.wake_false_hit
                    else -> R.string.wake_missed
                })
                view.setTextColor(when {
                    running || result == null -> muted
                    ok -> mint
                    else -> 0xFFFFCF87.toInt()
                })
            }
            status(callStatus, WakeTest.Kind.CALL, checks.call)
            status(otherStatus, WakeTest.Kind.OTHER, checks.other)
            info.setText(when {
                preparing -> R.string.tune_preparing_hint
                busy && trial?.kind == WakeTest.Kind.OTHER -> R.string.wake_testing_other
                busy -> R.string.wake_testing
                trial?.failed == true -> R.string.tune_failed_hint
                checks.other?.detected == true -> R.string.wake_false_hit_help
                checks.call?.detected == false -> R.string.wake_custom_help
                checks.passed && preview -> R.string.wake_confirm_apply
                checks.passed -> R.string.wake_adjust_done
                checks.call != null -> R.string.wake_testing_other
                else -> R.string.wake_preview_prompt
            })
            score.text = text(R.string.wake_decision,
                trial?.takeUnless { busy || it.failed }?.let { String.format(Locale.ROOT, "%.3f", it.peakMean) } ?: "—")
            chart.show(trial?.means.orEmpty(), trial?.threshold ?: cutoff)
            value.text = String.format(Locale.ROOT, "%.2f", cutoff / 100f)
            minus.enable(!busy && cutoff > 5)
            plus.enable(!busy && cutoff < 99)
            call.enable(!busy)
            other.enable(!busy)
            apply.enable(!busy && checks.passed)
        }
        render(null)
    }
}
