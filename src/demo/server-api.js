// Team backend (idea-support-server) client.
// The built app is served by the backend itself (daelim.minq.live/team3/), so every API path is
// resolved relative to the page: no API key, model or server address lives in the browser.
import { directions } from './data.js'

export const AUTH_KEY = 'idea-assist-server-auth-v1'
const guideTypes = { food: 'food', program: 'software', contest: 'contest' }

export function apiUrl(path, base = globalThis.document?.baseURI || 'http://127.0.0.1/') {
  return new URL(path.replace(/^\//, ''), base).href
}

export class ServerError extends Error {
  constructor(message, status, code) { super(message); this.name = 'ServerError'; this.status = status; this.code = code }
}

const randomPart = () => (globalThis.crypto?.randomUUID?.() || `${Date.now()}${Math.random()}`).replace(/[^a-z0-9]/gi, '').slice(0, 16)

export function createServerClient({ fetchImpl = (...args) => globalThis.fetch(...args), storage = globalThis.localStorage, base } = {}) {
  let categoryCache = null
  const readAuth = () => { try { const v = JSON.parse(storage?.getItem(AUTH_KEY) || 'null'); return v?.accessToken ? v : null } catch { return null } }
  const writeAuth = value => { try { value ? storage?.setItem(AUTH_KEY, JSON.stringify(value)) : storage?.removeItem(AUTH_KEY) } catch { /* memory only */ } }
  let auth = readAuth()

  async function raw(path, { method = 'GET', body, signal, token, onPartial } = {}) {
    let response
    try {
      response = await fetchImpl(apiUrl(path, base), { method, signal, headers: { ...(body ? { 'Content-Type': 'application/json' } : {}), ...(token ? { Authorization: `Bearer ${token}` } : {}) }, body: body ? JSON.stringify(body) : undefined })
    } catch (failure) {
      if (failure?.name === 'AbortError') throw failure
      throw new ServerError('팀 서버에 연결하지 못했어요. 인터넷 연결이나 서버 상태를 확인해 주세요.', 0)
    }
    if (response.ok && onPartial) return readStream(response, onPartial)
    const text = await response.text()
    let data = null
    try { data = text ? JSON.parse(text) : null } catch { data = null }
    if (!response.ok) {
      const retry = response.headers?.get?.('Retry-After')
      const message = data?.message || `팀 서버 요청이 실패했어요. (HTTP ${response.status})`
      throw new ServerError(response.status === 429 && retry ? `${message} ${retry}초 뒤에 다시 시도해 주세요.` : message, response.status, data?.code)
    }
    return data
  }

  // A throwaway guest account per browser keeps the demo login-free (ADR-008).
  // Only the issued tokens are kept; the random password is never stored.
  async function signInAsGuest(signal) {
    const id = `guest_${randomPart()}`, pw = `${randomPart()}${randomPart()}`
    await raw('app/user/sign-up', { method: 'POST', signal, body: { id, pw, email: `${id}@guest.idea-assist.app`, name: '게스트', birth: '2000-01-01' } })
    const tokens = await raw('app/user/login', { method: 'POST', signal, body: { id, pw } })
    auth = { ...tokens, id }
    writeAuth(auth)
    return auth
  }

  async function call(path, options = {}) {
    if (!auth) await signInAsGuest(options.signal)
    try { return await raw(path, { ...options, token: auth.accessToken }) }
    catch (failure) {
      if (failure.status !== 401) throw failure
      // Refresh once, then fall back to a fresh guest account.
      try {
        const refreshed = await raw('app/user/refresh-token', { method: 'POST', signal: options.signal, body: { refreshToken: auth.refreshToken } })
        auth = { ...auth, accessToken: refreshed.accessToken }; writeAuth(auth)
      } catch (refreshFailure) {
        if (refreshFailure?.name === 'AbortError') throw refreshFailure
        auth = null; writeAuth(null); await signInAsGuest(options.signal)
      }
      return raw(path, { ...options, token: auth.accessToken })
    }
  }

  async function categories(signal) {
    if (!categoryCache) categoryCache = (await call('app/categories', { signal })).items || []
    return categoryCache
  }

  async function resolveCategory(categoryId, topic, signal) {
    if (categoryId === 'custom') {
      const created = await call('app/categories', { method: 'POST', signal, body: { name: topic, guideType: 'general' } })
      categoryCache = null
      return created.category
    }
    const list = await categories(signal)
    const found = list.find(c => c.kind === 'default' && c.guideType === guideTypes[categoryId])
    if (!found) throw new ServerError('팀 서버에서 이 분야를 찾지 못했어요.', 404)
    return found
  }

  async function resolveCollisionCategories(signal) {
    const list = await categories(signal)
    return ['food', 'program', 'contest'].map(id => {
      const found = list.find(category => category.kind === 'default' && category.guideType === guideTypes[id])
      if (!found) throw new ServerError('팀 서버에서 충돌 조합 분야를 찾지 못했어요.', 404)
      return found
    })
  }

  // 스트리밍 생성: 서버가 아직 스트리밍 API를 모르면(404·405) 일반 생성으로 한 번 다시 요청한다.
  async function generate(path, body, { signal, onPartial } = {}) {
    if (!onPartial) return call(path, { method: 'POST', signal, body })
    try { return await call(`${path}/stream`, { method: 'POST', signal, body, onPartial }) }
    catch (failure) {
      if (failure?.status !== 404 && failure?.status !== 405) throw failure
      return call(path, { method: 'POST', signal, body })
    }
  }

  return {
    get account() { return auth?.id || '' },
    health: signal => raw('common/health', { signal }),
    resolveCategory,
	resolveCollisionCategories,
    // 내 단어: 서버에 등록해 아이디를 받아야 고정·생성에 쓸 수 있다 (같은 글자는 같은 아이디).
    addMyWord: ({ text, signal }) => call('app/words/mine', { method: 'POST', signal, body: { text } }).then(r => r.word),
    draw: ({ serverCategoryId, lockedWordIds = [], previousWordIds = [], signal }) => call('app/words/draw', { method: 'POST', signal, body: { categoryId: serverCategoryId, lockedWordIds, previousWordIds } }),
	drawCollision: ({ categoryIds, lockedWords = [], previousWordIds = [], signal }) => call('app/words/collision-draw', { method: 'POST', signal, body: { categoryIds, lockedWords, previousWordIds } }),
    // onPartial({ title, content })를 주면 생성 중인 글을 받는 대로 알려 준다.
    createIdea: ({ serverCategoryId, wordIds, direction, signal, onPartial }) => generate('app/ideas', { categoryId: serverCategoryId, wordIds, ...(direction ? { direction } : {}) }, { signal, onPartial }),
	createCollisionIdea: ({ categoryIds, wordIds, direction, signal, onPartial }) => generate('app/ideas/collision', { categoryIds, wordIds, ...(direction ? { direction } : {}) }, { signal, onPartial }),
    recombine: ({ serverIdeaId, signal, onPartial }) => generate(`app/ideas/${serverIdeaId}/recombine`, {}, { signal, onPartial }),
    names: ({ serverIdeaId, tone, variation = 0, signal }) => call(`app/ideas/${serverIdeaId}/names`, { method: 'POST', signal, body: { tone, variation } }),
    guide: ({ serverIdeaId, signal }) => call(`app/ideas/${serverIdeaId}/guide`, { method: 'POST', signal, body: {} }),
  }
}

// NDJSON 스트림(/app/ideas/stream)을 읽는다: delta 줄은 onPartial로, done 줄은 { idea, cached }로 반환한다.
export async function readStream(response, onPartial) {
  let result = null
  const handle = line => {
    if (!line.trim()) return
    let event
    try { event = JSON.parse(line) } catch { throw new ServerError('팀 서버 응답을 읽지 못했어요.', response.status) }
    if (event.type === 'delta') onPartial({ title: event.title || '', content: event.content || '' })
    else if (event.type === 'done') result = { idea: event.idea, cached: !!event.cached }
    else if (event.type === 'error') {
      const message = event.message || '팀 서버에서 생성하지 못했어요.'
      throw new ServerError(event.retryAfter ? `${message} ${event.retryAfter}초 뒤에 다시 시도해 주세요.` : message, event.code === 1107 ? 429 : 502, event.code)
    }
  }
  const reader = response.body?.getReader?.()
  if (!reader) (await response.text()).split('\n').forEach(handle)
  else {
    const decoder = new TextDecoder()
    let buffer = ''
    for (;;) {
      const { value, done } = await reader.read()
      buffer += decoder.decode(value || new Uint8Array(), { stream: !done })
      const lines = buffer.split('\n')
      buffer = lines.pop()
      lines.forEach(handle)
      if (done) { handle(buffer); break }
    }
  }
  if (!result) throw new ServerError('팀 서버 응답이 중간에 끊겼어요. 다시 시도해 주세요.', 0)
  return result
}

// Backend direction text = user condition + selected development direction (max 200 chars).
export function serverDirection(condition, directionId) {
  const label = directions.find(d => d.id === directionId)?.label
  return [condition, label].filter(Boolean).join(' · ').slice(0, 200)
}

const firstSentence = text => {
  const value = String(text || '').trim()
  const match = /^(.+?[.!?。])(\s|$)/s.exec(value)
  return (match ? match[1] : value).slice(0, 300)
}

// Convert a backend idea DTO into the app's idea record (saved in localStorage).
export function toAppIdea(dto, { categoryId, category, topic, condition, directionId, current } = {}) {
  const direction = directions.find(d => d.id === directionId)
  return {
    id: current?.id || dto.id,
    serverIdeaId: dto.id,
    serverCategoryId: dto.categoryId,
    title: dto.title,
    one_liner: firstSentence(dto.content),
    description: dto.content,
    steps: [],
    used_words: dto.words.map(w => w.text),
    wordIds: dto.words.map(w => w.id),
    categoryId, category, ...(topic ? { topic } : {}),
	...(dto.mode === 'collision' ? { collisionCategoryIds: dto.categoryIds, category: dto.categoryLabel || category, wordCategories: dto.categoryLabel?.split(' × ') || [] } : {}),
    condition: condition || '',
    source: dto.source === 'gemini' ? 'server-gemini' : 'server-mock',
    model: 'idea-support-server',
    guideLabel: dto.guideLabel,
    revision: current ? (current.revision || 1) + 1 : 1,
    ...(direction ? { direction: direction.id, what_changed: `'${direction.label}' 방향을 팀 서버에 전달해 다시 생성한 버전이에요.` } : {}),
  }
}
