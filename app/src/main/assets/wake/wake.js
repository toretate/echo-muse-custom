'use strict'

const $ = id => document.getElementById(id)
const ja = navigator.language.startsWith('ja')
const t = (jp, en) => ja ? jp : en
if (!ja) {
  document.documentElement.lang = 'en'
  document.title = 'Echo Muse · Wake word'
  document.querySelectorAll('[data-en]').forEach(el => { el.textContent = el.dataset.en })
}
for (let i = 0; i < 17; i++) document.querySelector('.wave').append(document.createElement('span'))

let token, library, model, worker, expiry
function clearSession() {
  clearTimeout(expiry)
  worker?.terminate()
  worker = library = model = token = undefined
  $('people').replaceChildren()
  $('results').replaceChildren()
  $('model-name').value = $('model-name').placeholder = ''
  $('name').textContent = $('code').textContent = ''
  $('noise').textContent = $('details').textContent = ''
}

window.addEventListener('pagehide', clearSession)
window.addEventListener('pageshow', e => { if (e.persisted) show('connect', 0) })

function show(id, step) {
  document.querySelectorAll('section').forEach(el => { el.hidden = el.id !== id })
  document.querySelectorAll('li').forEach((el, i) => {
    el.classList.toggle('finished', i < step)
    if (i === step) el.setAttribute('aria-current', 'step')
    else el.removeAttribute('aria-current')
  })
  const heading = $(id).querySelector('h1')
  heading.tabIndex = -1
  heading.focus({preventScroll: true})
  window.scrollTo(0, 0)
}

function error(message, retry, step) {
  $('message').textContent = message
  $('retry').onclick = retry
  show('error', step)
}

async function post(path, data) {
  const headers = {'X-Echo-Wake': '1'}
  if (token) headers['X-Wake-Session'] = token
  if (data) headers['Content-Type'] = 'application/json'
  const res = await fetch(path, {method: 'POST', headers, body: data && JSON.stringify(data),
    signal: AbortSignal.timeout(15000), credentials: 'omit'})
  if (!res.ok) throw new Error(String(res.status))
  if (res.status === 202) return null
  return res.json()
}

const reconnect = t('接続が終了しました。Echo Show で「PCで学習」を開き直し、表示されたアドレスにアクセスしてください。',
  'Connection ended. Reopen Train on PC on the device and visit the address it displays.')

async function connect() {
  $('request').disabled = true
  clearSession()
  try {
    const session = await post('/connect')
    token = session.token
    $('code').textContent = session.code.slice(0, 3) + ' ' + session.code.slice(3)
    show('approve', 0)
    do {
      await new Promise(resolve => setTimeout(resolve, 900))
      library = await post('/data')
    } while (!library)
    $('code').textContent = ''
    expiry = setTimeout(() => {
      clearSession()
      error(reconnect, connect, 0)
    }, 5 * 60 * 1000)
    $('model-name').value = $('model-name').placeholder = library.name
    for (const speaker of library.speakers) {
      const row = document.createElement('div')
      row.className = 'row'
      const label = document.createElement('span')
      label.textContent = member(speaker)
      const alias = document.createElement('input')
      alias.maxLength = 40
      alias.id = 'alias-' + speaker.number
      alias.value = speaker.alias
      alias.setAttribute('aria-label', member(speaker) + t('の別名', ' alias'))
      const count = document.createElement('span')
      count.textContent = speaker.clips.length + t('件', '')
      row.append(label, alias, count)
      $('people').append(row)
    }
    $('noise').textContent = t('生活音（全モデル共通）', 'Shared household sounds: ') +
      library.householdSounds.length + t('件　　似た言葉（このモデル）', ' · Similar phrases for this model: ') +
      library.similarPhrases.length + t('件', '')
    show('setup', 1)
  } catch (err) {
    clearSession()
    error(err.message === '409'
      ? t('ほかの接続が進行中です。Echo Show で接続状況を確認してください。', 'A connection is already in progress. Check the device.')
      : reconnect, connect, 0)
  } finally {
    $('request').disabled = false
  }
}

function member(s) {
  return t('メンバー', 'Member ') + String(s.number).padStart(2, '0')
}

function review(data) {
  model = data.model
  model.modelNumber = library.modelNumber
  model.name = $('model-name').value.trim() || library.name
  model.aliases = {}
  $('name').textContent = model.name
  $('results').replaceChildren()
  let warn = false
  const result = (label, score, expected) => {
    const hit = score > model.threshold / 100
    const row = document.createElement('div')
    row.className = 'result'
    const value = document.createElement('strong')
    if (hit !== expected) {
      warn = true
      value.className = 'miss'
    }
    value.textContent = (hit ? t('検出', 'Hit') : t('未検出', 'No hit')) + ' · ' + score.toFixed(3)
    row.append(label, value)
    $('results').append(row)
  }
  const labels = library.speakers.map(speaker => {
    const alias = $('alias-' + speaker.number).value.trim()
    model.aliases[speaker.number] = alias
    return alias || member(speaker)
  })
  labels.forEach((label, i) => {
    const duplicate = labels.indexOf(label) !== labels.lastIndexOf(label)
    result(duplicate ? member(library.speakers[i]) + ' · ' + label : label, data.hits[i], true)
  })
  result(t('共通の生活音', 'Shared household sound'), data.miss, false)
  if (data.similar !== null) {
    result(t('似た言葉（学習に使用・最大値）', 'Similar phrases (training clips, peak)'), data.similar, false)
  }
  $('details').textContent = t('各メンバーの5件目と、共通の生活音の3件目を学習から外して判定しました。検知ライン ',
    'Clip 5 per person and shared household sound 3 were held out for evaluation. Threshold ') + (model.threshold / 100).toFixed(2)
  $('details').textContent += data.similar === null
    ? t('。似た言葉は未確認です。端末で誤検知を試してください。', '. Similar phrases were not tested. Check for false triggers on the device.')
    : t('。似た言葉は学習に使った録音での結果です。端末でも別の言葉を試してください。', '. Similar phrases were also used for training. Try other phrases on the device.')
  $('warning').hidden = !warn
  show('review', 2)
}

function train() {
  const progress = document.querySelector('progress')
  progress.value = 0
  $('percent').value = '0%'
  show('working', 1)
  const failed = () => {
    worker?.terminate()
    error(t('学習を完了できませんでした。もう一度お試しください。', 'Training failed. Try again.'), train, 1)
  }
  try {
    worker = new Worker('/train.js')
    worker.onerror = failed
    worker.onmessage = ({data}) => {
      if (data.error) return failed()
      if (data.model) {
        worker.terminate()
        review(data)
      } else {
        progress.value = data.progress
        $('percent').value = data.progress + '%'
      }
    }
    worker.postMessage(library)
  } catch { failed() }
}

$('request').onclick = connect
document.querySelector('form').onsubmit = e => {
  e.preventDefault()
  train()
}
$('edit').onclick = () => show('setup', 1)
$('send').onclick = async () => {
  $('send').disabled = true
  try {
    await post('/model', model)
    clearSession()
    show('done', 3)
  } catch (err) {
    if (err.message === '400') {
      error(t('入力した名前を確認してください。', 'Check the names and try again.'), () => show('setup', 1), 2)
    } else {
      clearSession()
      error(reconnect, connect, 2)
    }
  } finally {
    $('send').disabled = false
  }
}
show('connect', 0)
