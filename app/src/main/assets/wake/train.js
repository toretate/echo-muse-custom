// Run TF.js in a worker so the UI stays responsive on CPU-only PCs.
'use strict'
// The bundled regenerator runtime assigns this global in strict mode. Declare it
// first so it never tries to construct a function under our no-eval CSP.
var regeneratorRuntime
importScripts('/tf.min.js')

const channels = 96, steps = 16, width = channels * steps, ending = channels * 4
function decode(clip) {
  return new Float32Array(Uint8Array.from(atob(clip), c => c.charCodeAt(0)).buffer)
}
function pack(values) {
  const bytes = new Uint8Array(values.buffer, values.byteOffset, values.byteLength)
  let text = ''
  for (let i = 0; i < bytes.length; i += 8192) text += String.fromCharCode(...bytes.subarray(i, i + 8192))
  return btoa(text)
}

function windows(clip, stride = 1) {
  const frames = decode(clip), result = []
  for (let i = 0; i + width <= frames.length; i += channels * stride) {
    result.push(frames.slice(i, i + width))
  }
  return result
}

async function train({speakers, householdSounds, similarPhrases, extractor}) {
  await tf.setBackend('cpu')
  await tf.ready()
  // Split entire utterances, never overlapping windows from the same recording.
  // Keep the holdouts fixed so a newly added example always participates in retraining.
  const positive = speakers.flatMap(s => s.clips.filter((_, i) => i !== 4).flatMap(clip => windows(clip)))
  // All model-specific phrases are for training, even if there is only one.
  const negative = householdSounds.filter((_, i) => i !== 2)
    .concat(similarPhrases).flatMap(clip => windows(clip, 2))
  const examples = [...positive, ...negative]
  const mean = new Float32Array(channels), scale = new Float32Array(channels)
  const n = examples.length * steps
  for (const row of examples) {
    for (let i = 0; i < width; i++) mean[i % channels] += row[i] / n
  }
  for (const row of examples) {
    for (let i = 0; i < width; i++) scale[i % channels] += (row[i] - mean[i % channels]) ** 2 / n
  }
  for (let c = 0; c < channels; c++) scale[c] = 1 / Math.sqrt(scale[c] + 0.01)
  function normalize(row) {
    return row.map((v, i) => (v - mean[i % channels]) * scale[i % channels])
  }

  // A single normalized reference for the end of the phrase. Limit overconfident
  // hits on a shared prefix, without comparing every recording on the device.
  function unit(row) {
    const length = Math.sqrt(row.reduce((sum, v) => sum + v * v, 0))
    return row.map(v => v / Math.max(length, 1e-6))
  }
  const scaled = row => row.subarray(width - ending).map((v, i) => v * scale[i % channels])
  const average = new Float32Array(ending)
  for (const row of positive) {
    const vector = unit(scaled(row))
    for (let i = 0; i < average.length; i++) average[i] += vector[i]
  }
  const reference = unit(average)

  const model = tf.sequential()
  model.add(tf.layers.dense({
    inputShape: [width], units: 32, activation: 'relu',
    kernelInitializer: tf.initializers.glorotUniform({seed: 42})
  }))
  model.add(tf.layers.dense({
    units: 1, activation: 'sigmoid', kernelInitializer: tf.initializers.glorotUniform({seed: 43})
  }))
  model.compile({optimizer: tf.train.adam(0.001), loss: 'binaryCrossentropy'})
  // Equal numbers per class, including when more family members are added.
  const x = [], y = []
  for (let i = 0; i < Math.max(positive.length, negative.length); i++) {
    x.push(normalize(positive[i % positive.length]), normalize(negative[i % negative.length]))
    y.push(1, 0)
  }
  const epochs = 16
  await model.fit(tf.tensor2d(x, [x.length, width]), tf.tensor2d(y, [x.length, 1]), {
    epochs, batchSize: 16, shuffle: false,
    callbacks: {onEpochEnd: epoch => self.postMessage({progress: Math.round((epoch + 1) * 100 / epochs)})}
  })

  function score(clip) {
    const rows = windows(clip)
    const outputs = tf.tidy(() => model.predict(tf.tensor2d(rows.map(normalize), [rows.length, width])).dataSync())
    const scores = rows.map((row, index) => {
      const similarity = unit(scaled(row)).reduce((sum, v, i) => sum + v * reference[i], 0)
      return Math.min(outputs[index], Math.max(0, similarity) ** 4)
    })
    let best = 0
    for (let i = 1; i < scores.length; i++) best = Math.max(best, Math.min(scores[i - 1], scores[i]))
    return best
  }
  const hits = speakers.map(s => score(s.clips[4]))
  const miss = score(householdSounds[2])
  // These clips were used for training. Report the strongest response separately
  // from the held-out sound so the browser can flag a known false trigger.
  const similar = similarPhrases.length ? Math.max(...similarPhrases.map(score)) : null
  if (![...hits, miss].every(Number.isFinite) || (similar !== null && !Number.isFinite(similar))) {
    throw new Error('Invalid evaluation')
  }
  // Leave some headroom below the lower quartile of family scores. Keep the
  // threshold above the held-out background score whenever possible.
  const sorted = [...hits].sort((a, b) => a - b)
  const q = (sorted.length - 1) / 4
  const low = sorted[Math.floor(q)], high = sorted[Math.ceil(q)]
  const quartile = low + (high - low) * (q % 1)
  const familyCutoff = Math.min(Math.round(quartile * 100) - 8, Math.floor(sorted[0] * 100) - 1)
  const threshold = Math.min(98, Math.max(40, familyCutoff, Math.ceil(miss * 100) + 1))
  const [w1, b1, w2, b2] = model.getWeights().map(t => pack(t.dataSync()))
  self.postMessage({
    model: {version: 1, extractor, threshold, center: pack(mean), scale: pack(scale), reference: pack(reference), w1, b1, w2, b2},
    hits, miss, similar
  })
}

self.onmessage = event => train(event.data).catch(() => {
  self.postMessage({error: true})
})
