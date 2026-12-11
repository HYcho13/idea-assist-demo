import test from 'node:test'
import assert from 'node:assert/strict'
import { apiUrl, createServerClient, serverDirection, toAppIdea, AUTH_KEY } from '../src/demo/server-api.js'
import { validateLibrary, freshLibrary, saveRecord } from '../src/demo/storage.js'

const memoryStorage = () => { const map = new Map(); return { getItem: k => map.get(k) ?? null, setItem: (k, v) => map.set(k, String(v)), removeItem: k => map.delete(k), map } }
const json = (status, body, headers = {}) => ({ ok: status < 400, status, headers: { get: k => headers[k] ?? null }, text: async () => JSON.stringify(body) })
const dto = { id: 'srv-1', categoryId: 'cat-food', words: [{ id: 'w1', text: '감자' }, { id: 'w2', text: '캠핑' }, { id: 'w3', text: '노을' }], direction: '', title: '노을 감자 캠프', content: '캠핑장에서 감자를 굽는 노을 코스입니다. 두 번째 문장.', source: 'mock', guideLabel: '만드는 법' }

test('API paths are resolved under the page path prefix', () => {
  assert.equal(apiUrl('app/ideas', 'https://daelim.minq.live/team3/'), 'https://daelim.minq.live/team3/app/ideas')
  assert.equal(apiUrl('/common/health', 'http://127.0.0.1:5180/'), 'http://127.0.0.1:5180/common/health')
})

test('first call signs up a guest, keeps only tokens, and sends the bearer token', async () => {
  const calls = [], storage = memoryStorage()
  const fetchImpl = async (url, init) => {
    calls.push({ url, init })
    if (url.endsWith('/app/user/sign-up')) return json(200, { uid: 'u1' })
    if (url.endsWith('/app/user/login')) return json(200, { accessToken: 'A1', refreshToken: 'R1' })
    if (url.endsWith('/app/categories')) return json(200, { items: [{ id: 'cat-food', kind: 'default', guideType: 'food' }] })
    throw new Error(`unexpected ${url}`)
  }
  const client = createServerClient({ fetchImpl, storage, base: 'https://x.test/team3/' })
  const category = await client.resolveCategory('food', '')
  assert.equal(category.id, 'cat-food')
  assert.deepEqual(calls.map(c => new URL(c.url).pathname), ['/team3/app/user/sign-up', '/team3/app/user/login', '/team3/app/categories'])
  assert.equal(calls[2].init.headers.Authorization, 'Bearer A1')
  const saved = JSON.parse(storage.getItem(AUTH_KEY))
  assert.equal(saved.accessToken, 'A1'); assert.equal(saved.pw, undefined)
  assert.match(client.account, /^guest_/)
})

test('401 refreshes the access token once and retries the request', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'old', refreshToken: 'R', id: 'guest_x' }))
  const seen = []
  const fetchImpl = async (url, init) => {
    seen.push(`${new URL(url).pathname} ${init.headers.Authorization || ''}`)
    if (url.endsWith('/app/user/refresh-token')) return json(200, { accessToken: 'new' })
    return init.headers.Authorization === 'Bearer new' ? json(200, { words: [] }) : json(401, { code: 2, message: 'INVALID_TOKEN' })
  }
  const client = createServerClient({ fetchImpl, storage, base: 'https://x.test/' })
  await client.draw({ serverCategoryId: 'c' })
  assert.deepEqual(seen, ['/app/words/draw Bearer old', '/app/user/refresh-token ', '/app/words/draw Bearer new'])
})

test('server error messages are shown as-is, with Retry-After for rate limits', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R' }))
  const client = createServerClient({ storage, base: 'https://x.test/', fetchImpl: async () => json(429, { code: 1107, message: '요청이 많아요.' }, { 'Retry-After': '30' }) })
  await assert.rejects(client.createIdea({ serverCategoryId: 'c', wordIds: ['a', 'b', 'c'] }), err => err.status === 429 && err.message === '요청이 많아요. 30초 뒤에 다시 시도해 주세요.')
})

test('my word is registered on the server and returned with its id', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R' }))
  const calls = []
  const client = createServerClient({ storage, base: 'https://x.test/team3/', fetchImpl: async (url, init) => { calls.push({ path: new URL(url).pathname, body: JSON.parse(init.body) }); return json(200, { word: { id: 'mw1', text: '우주 캠핑' }, count: 1 }) } })
  assert.deepEqual(await client.addMyWord({ text: '우주 캠핑' }), { id: 'mw1', text: '우주 캠핑' })
  assert.deepEqual(calls, [{ path: '/team3/app/words/mine', body: { text: '우주 캠핑' } }])
})

test('name maker posts the selected tone and variation to the idea endpoint', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R' }))
  let request
  const client = createServerClient({ storage, base: 'https://x.test/team3/', fetchImpl: async (url, init) => { request = { path: new URL(url).pathname, body: JSON.parse(init.body) }; return json(200, { tone: 'hip', names: ['감자 LAB', '노을 WAVE', '캠핑 MIX'], source: 'gemini' }) } })
  const result = await client.names({ serverIdeaId: 'srv-1', tone: 'hip', variation: 2 })
  assert.deepEqual(request, { path: '/team3/app/ideas/srv-1/names', body: { tone: 'hip', variation: 2 } })
  assert.equal(result.names.length, 3)
})

test('collision draw and generation use their dedicated server contracts', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R' }))
  const calls = []
  const fetchImpl = async (url, init) => {
    calls.push({ path: new URL(url).pathname, body: JSON.parse(init.body) })
    if (url.endsWith('/collision-draw')) return json(200, { words: [] })
    return json(201, { idea: { ...dto, mode: 'collision', categoryIds: ['c1', 'c2', 'c3'], categoryLabel: '음식 개발 × 프로그램 개발 × 공모전 주제' }, cached: false })
  }
  const client = createServerClient({ storage, base: 'https://x.test/team3/', fetchImpl })
  await client.drawCollision({ categoryIds: ['c1', 'c2', 'c3'], lockedWords: [{ categoryId: 'c1', wordId: 'w1' }], previousWordIds: ['w1', 'w2', 'w3'] })
  const result = await client.createCollisionIdea({ categoryIds: ['c1', 'c2', 'c3'], wordIds: ['w1', 'w2', 'w3'], direction: '작게' })
  assert.deepEqual(calls, [
    { path: '/team3/app/words/collision-draw', body: { categoryIds: ['c1', 'c2', 'c3'], lockedWords: [{ categoryId: 'c1', wordId: 'w1' }], previousWordIds: ['w1', 'w2', 'w3'] } },
    { path: '/team3/app/ideas/collision', body: { categoryIds: ['c1', 'c2', 'c3'], wordIds: ['w1', 'w2', 'w3'], direction: '작게' } },
  ])
  assert.equal(result.idea.mode, 'collision')
})

test('develop direction combines the user condition with the chosen direction (max 200 chars)', () => {
  assert.equal(serverDirection('혼자서도 쉽게', 'realistic'), '혼자서도 쉽게 · 더 현실적으로')
  assert.equal(serverDirection('', 'fun'), '더 재미있게')
  assert.equal(serverDirection('가'.repeat(250), 'fun').length, 200)
})

test('backend idea converts to an app record that the library accepts and saves', () => {
  const idea = toAppIdea(dto, { categoryId: 'food', category: '음식 개발', condition: '' })
  assert.equal(idea.one_liner, '캠핑장에서 감자를 굽는 노을 코스입니다.')
  assert.deepEqual(idea.used_words, ['감자', '캠핑', '노을']); assert.deepEqual(idea.wordIds, ['w1', 'w2', 'w3'])
  assert.equal(idea.source, 'server-mock'); assert.deepEqual(idea.steps, [])
  const library = saveRecord(freshLibrary(), idea, { name: '서버 아이디어', folderId: 'default' })
  assert.equal(validateLibrary(JSON.parse(JSON.stringify(library))).ideas[0].serverIdeaId, 'srv-1')
  const developed = toAppIdea({ ...dto, id: 'srv-2' }, { categoryId: 'food', directionId: 'premium', current: idea })
  assert.equal(developed.id, idea.id); assert.equal(developed.serverIdeaId, 'srv-2'); assert.equal(developed.revision, 2)
  assert.match(developed.what_changed, /더 고급스럽게/)
})

test('local records still need exactly three steps', () => {
  const local = { ...toAppIdea(dto, { categoryId: 'food' }), serverIdeaId: undefined }
  const library = saveRecord(freshLibrary(), local, { name: '로컬', folderId: 'default' })
  assert.throws(() => validateLibrary(JSON.parse(JSON.stringify(library))))
})

test('random condition picks one condition that differs from the current one', async () => {
  const { conditions, randomCondition } = await import('../src/demo/data.js')
  assert.ok(conditions.length >= 10)
  for (const current of conditions) {
    const next = randomCondition(current)
    assert.ok(conditions.includes(next)); assert.notEqual(next, current)
  }
  assert.equal(randomCondition('', () => 0), conditions[0])
})

const ndjson = (chunks, status = 200) => {
  const encoder = new TextEncoder()
  const body = new ReadableStream({ start(controller) { chunks.forEach(c => controller.enqueue(encoder.encode(c))); controller.close() } })
  return { ok: status < 400, status, headers: { get: () => null }, body, text: async () => chunks.join('') }
}

test('streaming generation reports partial text as it arrives and returns the saved idea', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R', id: 'guest_x' }))
  const paths = []
  const lines = [{ type: 'delta', title: '노을', content: '' }, { type: 'delta', title: '노을 감자 캠프', content: '캠핑장에서' }, { type: 'done', idea: dto, cached: false }].map(l => JSON.stringify(l) + '\n').join('')
  // 줄 중간에서 잘린 조각도 이어 붙여 읽어야 한다.
  const chunks = [lines.slice(0, 17), lines.slice(17, 60), lines.slice(60)]
  const client = createServerClient({ storage, base: 'https://x.test/team3/', fetchImpl: async url => { paths.push(new URL(url).pathname); return ndjson(chunks) } })
  const seen = []
  const result = await client.createIdea({ serverCategoryId: 'c', wordIds: ['w1', 'w2', 'w3'], onPartial: p => seen.push(p) })
  assert.deepEqual(paths, ['/team3/app/ideas/stream'])
  assert.deepEqual(seen, [{ title: '노을', content: '' }, { title: '노을 감자 캠프', content: '캠핑장에서' }])
  assert.equal(result.idea.id, 'srv-1'); assert.equal(result.cached, false)
})

test('an error line after streaming started becomes a ServerError', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R', id: 'guest_x' }))
  const client = createServerClient({ storage, base: 'https://x.test/', fetchImpl: async () => ndjson([JSON.stringify({ type: 'delta', title: 't', content: 'c' }) + '\n' + JSON.stringify({ type: 'error', code: 1110, message: 'AI 응답 시간이 초과되었습니다.' }) + '\n']) })
  await assert.rejects(client.recombine({ serverIdeaId: 'srv-1', onPartial: () => {} }), err => err.code === 1110 && err.message === 'AI 응답 시간이 초과되었습니다.')
})

test('a stream cut before the done line is an error', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R', id: 'guest_x' }))
  const client = createServerClient({ storage, base: 'https://x.test/', fetchImpl: async () => ndjson([JSON.stringify({ type: 'delta', title: 't', content: 'c' }) + '\n']) })
  await assert.rejects(client.createIdea({ serverCategoryId: 'c', wordIds: ['a', 'b', 'c'], onPartial: () => {} }), /끊겼어요/)
})

test('falls back to the normal endpoint when the server has no streaming API yet', async () => {
  const storage = memoryStorage(); storage.setItem(AUTH_KEY, JSON.stringify({ accessToken: 'A', refreshToken: 'R', id: 'guest_x' }))
  const paths = []
  const client = createServerClient({ storage, base: 'https://x.test/', fetchImpl: async url => { const path = new URL(url).pathname; paths.push(path); return path.endsWith('/stream') ? json(404, { code: 1102 }) : json(201, { idea: dto, cached: false }) } })
  const result = await client.recombine({ serverIdeaId: 'srv-1', onPartial: () => {} })
  assert.deepEqual(paths, ['/app/ideas/srv-1/recombine/stream', '/app/ideas/srv-1/recombine'])
  assert.equal(result.idea.id, 'srv-1')
})
