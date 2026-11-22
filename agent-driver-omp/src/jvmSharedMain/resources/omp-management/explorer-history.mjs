import { AskTool, recoverAskQuestions } from '@oh-my-pi/pi-coding-agent/tools/ask';
import { mkdtemp, open, unlink } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { randomUUID } from 'node:crypto';
import { parseAttachmentPrompt } from './attachment-prompts.mjs';
export { parseAttachmentPrompt } from './attachment-prompts.mjs';
import { compileHistoryQuery, findHistoryMatch } from './history-search.mjs';
import { isDeepStrictEqual } from 'node:util';
import { sameMessageContent, sessionMessagePersistenceKey } from '@oh-my-pi/pi-coding-agent/session/turn-persistence';
import { isUserRequestEntry, transcriptEntryMessage, userTurnDraft } from '@oh-my-pi/pi-tui/chat/transcript-entry';

const PAGE_SIZE = 256;
const MAX_SNAPSHOTS = 4;
const MAX_REVISIONS = 64;
const MAX_RETAINED_CHANGES = 8192;
const SEARCH_PAGE_SIZE = 64;
const indexes = new WeakMap();

export function presentedUserPrompt(entry) {
  if (!isUserRequestEntry(entry)) return null;
  const text = userTurnDraft(entry);
  return typeof text === 'string' ? parseAttachmentPrompt(text) : null;
}
export function presentedUserEntry(entry) {
  const prompt = presentedUserPrompt(entry);
  return prompt ? { ...entry, userText: prompt.text, attachments: prompt.attachments } : entry;
}

// Session entries are native references, not body clones. Native persistence
// replaces message payloads; rollback may also reparent an existing entry.
function stamp(value) {
  return value && typeof value === 'object' ? Object.entries(value) : null;
}
function matches(value, saved) {
  if (!saved) return value == null;
  if (!value || typeof value !== 'object') return false;
  let count = 0;
  for (const key in value) if (Object.hasOwn(value, key)) count++;
  return count === saved.length && saved.every(([key, item]) => value[key] === item);
}
function textPrefix(content, limit = 200) {
  if (typeof content === 'string') return content.slice(0, limit);
  let text = '';
  if (Array.isArray(content)) for (const block of content) {
    if (block.type !== 'text' || typeof block.text !== 'string') continue;
    if (text) text += '\n';
    text += block.text.slice(0, limit - text.length);
    if (text.length >= limit) break;
  }
  return text.slice(0, limit);
}
function summary(entry) {
  const message = entry.type === 'message' ? entry.message : undefined;
  const content = message?.content ?? entry.content;
  const prompt = presentedUserPrompt(entry);
  const searchText = prompt ? textPrefix([prompt.text, ...prompt.attachments.map(file => file.name)].filter(Boolean).join('\n'))
    : textPrefix(content ?? entry.text ?? entry.summary ?? entry.model ?? entry.title ?? entry.label ?? entry.name ?? '');
  const role = message?.role ?? (entry.type === 'custom_message' ? 'custom' : null);
  const type = role === 'toolResult' && message.toolName === 'ask' ? 'ask' : entry.type;
  const prefix = role === 'user' ? '用户' : role === 'assistant' ? '助手' : role === 'toolResult'
    ? message.toolName ?? '工具结果' : entry.type;
  const titleText = prompt?.attachments.length && !prompt.text.trim() ? `${prompt.attachments.length}个附件` : searchText;
  const title = `${prefix}${titleText ? ` · ${titleText.replace(/\s+/g, ' ').trim()}` : ''}`.slice(0, 120);
  const hasText = prompt ? prompt.text.trim().length > 0 : typeof content === 'string' ? content.length > 0 : Array.isArray(content) && content.some(block => block.type === 'text' && block.text?.length > 0);
  const hasCommand = role === 'assistant' && Array.isArray(content) && content.some(block => block.type === 'toolCall' &&
    (typeof block.arguments?.command === 'string' || typeof block.arguments?.code === 'string'));
  return { id: entry.id, parentId: entry.parentId, type, role, title, searchText,
    timestamp: entry.timestamp ?? message?.timestamp ?? null, navigable: entry.type !== 'label',
    hasCopyContent: !!(hasText || hasCommand || entry.summary?.length), copyBlockCount: null };
}
function refresh(manager) {
  const sessionId = manager.getSessionId();
  let state = indexes.get(manager);
  if (!state || state.sessionId !== sessionId) {
    state = { sessionId, generation: randomUUID(), sequence: 0, nodeSequence: 0, pass: 0,
      records: new Map(), order: [], revisions: [], retainedChanges: 0, snapshots: new Map(), searches: new Map() };
    indexes.set(manager, state);
  }
  const entries = manager.getEntries(); // A shallow array copy is intentional.
  const pass = ++state.pass, labels = new Map(), upserts = new Map(), removedIds = [];
  let orderChanged = entries.length !== state.order.length;
  const reordered = entries.some((entry, index) => index < state.order.length && state.order[index] !== entry.id);
  for (let index = 0; index < entries.length; index++) {
    const entry = entries[index];
    if (state.order[index] !== entry.id) orderChanged = true;
    let record = state.records.get(entry.id);
    if (!record || record.entry !== entry || !matches(entry, record.stamp) || !matches(entry.message, record.messageStamp)) {
      record = { entry, stamp: stamp(entry), messageStamp: stamp(entry.message), base: summary(entry),
        ownVersion: ++state.nodeSequence, node: record?.node,
        calls: entry.type === 'message' && entry.message.role === 'assistant' && Array.isArray(entry.message.content)
          ? entry.message.content.filter(block => block.type === 'toolCall') : [],
        userRequest: isUserRequestEntry(entry) };
      state.records.set(entry.id, record);
    }
    record.seen = pass;
    if (entry.type === 'label') {
      if (entry.label == null) labels.delete(entry.targetId);
      else labels.set(entry.targetId, entry.label);
    }
  }
  for (const [id, record] of state.records) if (record.seen !== pass) {
    state.records.delete(id); removedIds.push(id);
  }
  // Resolve the nearest assistant on this exact ancestry, not a global tool-id
  // map: forked branches can legitimately contain identical tool-call IDs.
  const pending = [];
  function ancestry(record) {
    if (!record || record.ancestryPass === pass) return record?.assistant;
    let cursor = record, owner;
    while (cursor && cursor.ancestryPass !== pass) {
      if (cursor.walkPass === pass) throw Error('Native history contains a parent cycle');
      cursor.walkPass = pass;
      pending.push(cursor);
      if (cursor.entry.type === 'message' && cursor.entry.message.role === 'assistant') { owner = cursor; break; }
      if (cursor.userRequest) break;
      cursor = state.records.get(cursor.entry.parentId);
    }
    if (cursor?.ancestryPass === pass) owner = cursor.assistant;
    while (pending.length) {
      const item = pending.pop();
      item.assistant = owner; item.ancestryPass = pass;
    }
    return record.assistant;
  }
  for (const entry of entries) {
    const record = state.records.get(entry.id);
    const owner = ancestry(record);
    const dependency = entry.type === 'message' && entry.message.role === 'toolResult' ? owner : undefined;
    const version = `${state.generation}:${record.ownVersion}:${dependency?.ownVersion ?? 0}`;
    const label = labels.get(entry.id) ?? null;
    if (!record.node || record.node.version !== version || record.node.label !== label) {
      record.node = Object.freeze({ ...record.base, version, label });
      upserts.set(entry.id, record.node);
    }
  }
  const sessionFile = manager.getSessionFile() ?? null, leafId = manager.getLeafId();
  if (!state.revision || upserts.size || removedIds.length || orderChanged || state.leafId !== leafId || state.sessionFile !== sessionFile) {
    state.revision = `${state.generation}:${++state.sequence}`;
    const change = { revision: state.revision, nodes: [...upserts.values()], removedIds, reordered };
    state.revisions.push(change);
    state.retainedChanges += change.nodes.length + removedIds.length;
    while (state.revisions.length > MAX_REVISIONS || (state.retainedChanges > MAX_RETAINED_CHANGES && state.revisions.length > 1)) {
      const removed = state.revisions.shift();
      state.retainedChanges -= removed.nodes.length + removed.removedIds.length;
    }
    // The oldest revision is a baseline, not a retained full-history delta.
    if (state.retainedChanges > MAX_RETAINED_CHANGES) {
      state.revisions[0] = { revision: state.revision, nodes: [], removedIds: [] };
      state.retainedChanges = 0;
    }
  }
  if (orderChanged) state.order = entries.map(entry => entry.id);
  state.sessionFile = sessionFile; state.leafId = leafId;
  return state;
}

export function historySnapshot(manager, request = {}) {
  let state = indexes.get(manager);
  if (request.cursor != null) {
    if (typeof request.cursor !== 'string' || request.since != null) throw Error('Invalid native history cursor');
    const [id, offsetText, extra] = request.cursor.split(':');
    const snapshot = state?.sessionId === manager.getSessionId() && state.snapshots.get(id);
    const offset = Number(offsetText);
    if (!snapshot || extra !== undefined || !Number.isSafeInteger(offset) || offset <= 0 || offset % PAGE_SIZE || offset >= snapshot.nodes.length + snapshot.removedIds.length)
      throw Error('Native history cursor expired; reload the history index');
    return page(snapshot, offset);
  }
  state = refresh(manager);
  const sinceIndex = state.revisions.findIndex(change => change.revision === request.since);
  const reset = request.since == null || sinceIndex < 0 || state.revisions.slice(sinceIndex + 1).some(change => change.reordered);
  let nodes, removedIds;
  if (reset) {
    nodes = state.order.map(id => state.records.get(id).node); removedIds = [];
  } else {
    const changed = new Map(), removed = new Set();
    for (let index = sinceIndex + 1; index < state.revisions.length; index++) {
      const change = state.revisions[index];
      for (const id of change.removedIds) { changed.delete(id); removed.add(id); }
      for (const node of change.nodes) { removed.delete(node.id); changed.set(node.id, node); }
    }
    nodes = [...changed.values()]; removedIds = [...removed];
  }
  const snapshot = { id: randomUUID(), sessionId: state.sessionId, sessionFile: state.sessionFile,
    leafId: state.leafId, revision: state.revision, reset, nodes, removedIds };
  if (nodes.length + removedIds.length > PAGE_SIZE) {
    state.snapshots.set(snapshot.id, snapshot);
    while (state.snapshots.size > MAX_SNAPSHOTS) state.snapshots.delete(state.snapshots.keys().next().value);
  }
  return page(snapshot, 0);
}
function page(snapshot, offset) {
  return { sessionId: snapshot.sessionId, sessionFile: snapshot.sessionFile, leafId: snapshot.leafId,
    revision: snapshot.revision, reset: snapshot.reset, nodes: snapshot.nodes.slice(offset, offset + PAGE_SIZE),
    removedIds: snapshot.removedIds.slice(Math.max(0, offset - snapshot.nodes.length), Math.max(0, offset + PAGE_SIZE - snapshot.nodes.length)),
    nextCursor: offset + PAGE_SIZE < snapshot.nodes.length + snapshot.removedIds.length ? `${snapshot.id}:${offset + PAGE_SIZE}` : null };
}

// Only an explicit search visits complete message bodies. Search snapshots retain
// excerpts and native identities, never copies of the entire transcript.
export function historySearch(manager, request = {}) {
  const query = typeof request.query === 'string' ? request.query.trim() : '';
  if (!query || query.length > 256) throw Error('请输入不超过 256 字的查找内容');
  if (request.sessionId !== manager.getSessionId()) throw Error('查找所属会话已变化，请重新查找');
  let state = indexes.get(manager), snapshot, offset = 0;
  if (request.cursor != null) {
    if (typeof request.cursor !== 'string') throw Error('全文查找游标无效，请重新查找');
    const [id, offsetText, extra] = request.cursor.split(':');
    snapshot = state?.sessionId === manager.getSessionId() && state.searches.get(id);
    offset = Number(offsetText);
    if (!snapshot || snapshot.query !== query || snapshot.sessionFile !== (manager.getSessionFile() ?? null) || extra !== undefined ||
      !Number.isSafeInteger(offset) || offset <= 0 || offset % SEARCH_PAGE_SIZE || offset >= snapshot.matches.length)
      throw Error('全文查找已过期，请重新查找');
  } else {
    state = refresh(manager);
    if (request.revision !== state.revision) throw Error('会话历史已更新，请重新查找');
    const pattern = compileHistoryQuery(query);
    const matches = [];
    for (const id of state.order) {
      const record = state.records.get(id);
      const match = findHistoryMatch(record.entry, pattern, presentedUserPrompt);
      if (match) matches.push({ entryId: id, version: record.node.version, ...match });
    }
    snapshot = { id: randomUUID(), sessionId: state.sessionId, sessionFile: state.sessionFile,
      revision: state.revision, query, matches };
    state.searches.set(snapshot.id, snapshot);
    while (state.searches.size > MAX_SNAPSHOTS) state.searches.delete(state.searches.keys().next().value);
  }
  return { sessionId: snapshot.sessionId, sessionFile: snapshot.sessionFile, revision: snapshot.revision,
    query, matches: snapshot.matches.slice(offset, offset + SEARCH_PAGE_SIZE), total: snapshot.matches.length,
    nextCursor: offset + SEARCH_PAGE_SIZE < snapshot.matches.length ? `${snapshot.id}:${offset + SEARCH_PAGE_SIZE}` : null };
}

function detailRecord(manager, request) {
  if (!['preview', 'raw', 'copy', 'ask', 'identity'].includes(request.kind)) throw Error('Unknown native history detail kind');
  const state = refresh(manager), record = state.records.get(request.entryId);
  if (!record || (request.kind !== 'identity' || request.version != null) &&
    (typeof request.version !== 'string' || record.node.version !== request.version))
    throw Error('Stale native history entry; refresh the index and retry');
  return { state, record };
}

export function historyDetail(manager, request) {
  const { state, record } = detailRecord(manager, request);
  return selectedHistoryDetail(state, record, request);
}

function selectedHistoryDetail(state, record, request) {
  const result = { sessionId: state.sessionId, entryId: record.entry.id, version: record.node.version };
  if (request.kind === 'raw') return { ...result, rawRecord: JSON.stringify(record.entry) };
  if (request.kind === 'identity') return { ...result, entry: record.entry };
  const message = record.entry.type === 'message' ? record.entry.message : undefined;
  const calls = message?.role === 'toolResult'
    ? (record.assistant?.calls ?? []).filter(call => call.id === message.toolCallId) : record.calls;
  const prompt = record.userRequest ? presentedUserPrompt(record.entry) : null;
  return { ...result, entry: record.entry, calls,
    ...(prompt ? { userText: prompt.text, attachments: prompt.attachments } : {}) };
}

export async function historyDetailResponse(manager, request, channel) {
  const { state, record } = detailRecord(manager, request);
  if (fitsJson(record.entry, 128 * 1024)) {
    const result = selectedHistoryDetail(state, record, request);
    if (fitsJson(result, 256 * 1024)) return result;
  }
  if (request.kind === 'identity') return { sessionId: state.sessionId, entryId: record.entry.id, version: record.node.version,
    entry: replayMetadata(record.entry, false) };
  const position = historyPosition(manager);
  const entry = { ...record.entry };
  const version = record.node.version;
  const identityChannel = { ...channel, isCurrent: () => channel.isCurrent() && historyPosition(manager).leafId === position.leafId };
  let ask = {};
  if (['ask', 'preview'].includes(request.kind)) {
    const { message } = entry;
    if (message?.role === 'toolResult' && message.toolName === 'ask') {
      const calls = (record.assistant?.calls ?? []).filter(call => call.id === message.toolCallId);
      const projected = replayMetadata(entry, true).projection;
      if (projected && fitsJson(calls, 64 * 1024)) ask = { entry: { message: projected }, calls };
    }
  }
  const descriptor = await writeHistoryArtifact(request, identityChannel, position, [entry],
    value => ({ ...replayMetadata(value, false), title: record.node.title }), true);
  return { ...descriptor, entryId: entry.id, version, ...ask };
}

// RPC omits undefined object properties (native custom messages keep optional
// fields explicitly undefined). Compare the complete wire structure without
// cloning/stringifying any bodies; only the selected identity candidates reach
// this path. No text, timestamp, or metadata is relaxed.
function sameWireMessage(left, right) {
  if (left === right) return true;
  if (!left || !right || typeof left !== 'object' || typeof right !== 'object') return isDeepStrictEqual(left, right);
  if (Array.isArray(left) || Array.isArray(right)) {
    return Array.isArray(left) && Array.isArray(right) && left.length === right.length &&
      left.every((item, index) => sameWireMessage(item === undefined ? null : item, right[index]));
  }
  let count = 0;
  for (const key in left) if (Object.hasOwn(left, key) && left[key] !== undefined) {
    count++;
    if (!Object.hasOwn(right, key) || !sameWireMessage(left[key], right[key])) return false;
  }
  return count === Object.keys(right).length;
}

export function historyFind(manager, request) {
  const message = request.message;
  if (!message || typeof message !== 'object') throw Error('A selected native message is required');
  const key = sessionMessagePersistenceKey(message);
  const state = refresh(manager), candidates = [];
  for (const id of state.order) {
    const entry = state.records.get(id).entry;
    if (key !== undefined) {
      if (entry.type === 'message' && sessionMessagePersistenceKey(entry.message) === key &&
        (message.role !== 'assistant' || entry.message.errorMessage === message.errorMessage) && sameMessageContent(entry.message, message)) candidates.push(entry.id);
    } else {
      // These native roles use dedicated append paths, not turn-persistence
      // keys. Require the entire restored message, never a text/title match.
      const candidate = entry.type === 'message' ? entry.message
        : entry.type === 'custom_message' && message.role === 'custom' && entry.customType === message.customType
          ? transcriptEntryMessage(entry) : undefined;
      if (candidate?.role === message.role && candidate.timestamp === message.timestamp && sameWireMessage(candidate, message)) candidates.push(entry.id);
    }
  }
  if (!candidates.length) throw Error('Selected message is not persisted in this native session');
  if (candidates.length > 1) {
    const onBranch = new Set(manager.getBranch().map(entry => entry.id));
    const current = candidates.filter(id => onBranch.has(id));
    if (current.length === 1) return { sessionId: state.sessionId, entryId: current[0] };
    throw Error('Selected native message identity is ambiguous');
  }
  return { sessionId: state.sessionId, entryId: candidates[0] };
}

// Count a conservative UTF-8 upper bound without encoding or copying giant values. The
// bounded walk also accounts for JSON escaping and stops as soon as it exceeds the limit.
function fitsJson(value, remaining) {
  function stringFits(text) {
    if (text.length + 2 > remaining) return false;
    remaining -= 2;
    for (let index = 0; index < text.length; index++) {
      const code = text.charCodeAt(index);
      remaining -= code < 32 || code >= 0xd800 && code <= 0xdfff ? 6 : code === 34 || code === 92 ? 2 : code < 128 ? 1 : code < 2048 ? 2 : 3;
      if (remaining < 0) return false;
    }
    return true;
  }
  function visit(item, depth) {
    if (depth > 100 || --remaining < 0) return false;
    if (typeof item === 'string') return stringFits(item);
    if (item === null || typeof item !== 'object') return (remaining -= 32) >= 0;
    if (Array.isArray(item)) return item.length <= remaining && item.every(child => visit(child, depth + 1));
    for (const key in item) if (Object.hasOwn(item, key) && (!stringFits(key) || !visit(item[key], depth + 1))) return false;
    return true;
  }
  return visit(value, 0);
}

// For a single entry too large to encode at once, preserve the same JSON values on disk
// without a whole-record string/Buffer. Escape each string in independently sized pieces.
function* quotedParts(text) {
  yield '"';
  for (let offset = 0; offset < text.length;) {
    let end = Math.min(text.length, offset + 16384);
    const last = text.charCodeAt(end - 1);
    if (end < text.length && last >= 0xd800 && last <= 0xdbff) --end;
    yield JSON.stringify(text.slice(offset, end)).slice(1, -1);
    offset = end;
  }
  yield '"';
}

function* jsonParts(value, key = '') {
  if (value && typeof value.toJSON === 'function') value = value.toJSON(key);
  if (typeof value === 'string') yield* quotedParts(value);
  else if (!value || typeof value !== 'object') yield JSON.stringify(value) ?? 'null';
  else if (Array.isArray(value)) {
    yield '[';
    for (let index = 0; index < value.length; index++) {
      if (index) yield ',';
      yield* jsonParts(value[index], String(index));
    }
    yield ']';
  } else {
    yield '{';
    let first = true;
    for (const property in value) if (Object.hasOwn(value, property)) {
      const item = value[property];
      if (item === undefined || typeof item === 'function' || typeof item === 'symbol') continue;
      if (!first) yield ',';
      first = false;
      yield* quotedParts(property);
      yield ':';
      yield* jsonParts(item, property);
    }
    yield '}';
  }
}

async function writeEntry(handle, entry, isCurrent) {
  if (fitsJson(entry, 256 * 1024)) {
    await handle.writeFile(`${JSON.stringify(entry)}\n`);
    return;
  }
  let pending = '';
  for (const part of jsonParts(entry)) {
    pending += part;
    if (pending.length >= 64 * 1024) {
      if (!isCurrent()) throw Error('Native history artifact instance is stale');
      await handle.writeFile(pending);
      pending = '';
    }
  }
  await handle.writeFile(`${pending}\n`);
}

function replayMetadata(entry, includeProjection) {
  const message = entry.message;
  const metadata = { id: entry.id, parentId: entry.parentId ?? null, type: entry.type, messageId: entry.messageId,
    role: message?.role, timestamp: message?.timestamp, responseId: message?.responseId,
    toolCallId: message?.toolCallId, firstKeptEntryId: entry.firstKeptEntryId };
  if (includeProjection && message) {
    // An exceptional record still has a useful previewable payload on disk. Keep ordinary
    // Ask/Todo metadata and usage live if it fits independently of that record's body.
    const { role, timestamp, responseId, toolCallId, toolName, usage, model, provider, isError } = message;
    const projected = { role, timestamp, responseId, toolCallId, toolName, usage, model, provider, isError };
    if (role === 'assistant' && Array.isArray(message.content)) {
      const calls = [];
      // Keep small Ask arguments; ordinary tools only need identity here. Full
      // arguments, text, images and tool output remain in the original on disk.
      let budget = 48 * 1024;
      for (const block of message.content) {
        if (block?.type !== 'toolCall' || typeof block.name !== 'string' || typeof block.id !== 'string') continue;
        const identity = { type: 'toolCall', id: block.id, name: block.name };
        const ask = block.name.toLowerCase() === 'ask' && fitsJson(block.arguments, Math.min(budget, 32 * 1024));
        const projectedCall = ask ? { ...identity, arguments: block.arguments } : identity;
        if (!fitsJson(projectedCall, budget)) continue;
        budget -= Buffer.byteLength(JSON.stringify(projectedCall)) + 1;
        calls.push(projectedCall);
        if (budget <= 0) break;
      }
      if (fitsJson(calls, 48 * 1024)) projected.content = calls;
    } else if (role === 'toolResult' && typeof toolName === 'string' &&
      ['ask', 'todo', 'todo_write', 'todowrite'].includes(toolName.toLowerCase()) && fitsJson(message.details, 48 * 1024)) {
      projected.details = message.details;
    }
    if (fitsJson(projected, 64 * 1024)) metadata.projection = projected;
  }
  return metadata;
}

/** Large child baselines and accumulated events use the same private transfer. */
export async function childSnapshotResponse(snapshot, request, { directory, instance, isCurrent }) {
  if (fitsJson(snapshot, 512 * 1024)) return snapshot;
  if (!directory || !instance || request.instance !== instance || !/^[a-f0-9-]{36}$/.test(request.id ?? ''))
    throw Error('Invalid child snapshot request');
  const { entries, messageIds, ...rest } = snapshot;
  const identity = { instance, instanceKey: request.instanceKey, sessionId: snapshot.sessionId, cursor: snapshot.cursor };
  const body = { ...rest, ...identity };
  if (entries) {
    const byId = new Map(entries.map(entry => [entry.id, entry]));
    const branch = [], seen = new Set();
    for (let id = snapshot.leafId; id != null;) {
      const entry = byId.get(id);
      if (!entry || seen.has(id)) throw Error('Child snapshot ancestry is invalid');
      seen.add(id);
      branch.push(messageIds?.[id] === undefined ? entry : { ...entry, messageId: messageIds[id] });
      id = entry.parentId;
    }
    body.entries = branch.reverse();
  }
  const artifact = `child-${request.id}.json`;
  const path = join(directory, artifact);
  const handle = await open(path, 'wx', 0o600);
  try {
    try { await writeEntry(handle, body, isCurrent); }
    finally { await handle.close(); }
    if (!isCurrent()) throw Error('Child snapshot instance is stale');
    return { ...identity, artifact };
  } catch (error) {
    await unlink(path).catch(cleanup => { if (cleanup.code !== 'ENOENT') throw cleanup; });
    throw error;
  }
}


/** Only the small descriptor is returned in a management response. The receiver consumes
 * the private artifact incrementally and can archive an individual oversized payload. */
export async function historyArtifact(manager, request, channel) {
  const position = historyPosition(manager);
  const { sessionId, leafId } = position;
  if (request.sessionId != null && request.sessionId !== sessionId ||
    Object.hasOwn(request, 'leafId') && request.leafId !== leafId)
    throw Error('Stale native history position');
  const replay = request.op === 'explorer_history_replay';
  const nativeBranch = leafId === null ? [] : manager.getBranch(leafId);
  // Native persistence can replace payloads and reparent entries while writes yield. Freeze
  // the entry envelopes now; the referenced native bodies are not cloned or aggregated.
  const branch = replay ? nativeBranch.map(entry => ({ ...entry })) : nativeBranch.map(entry => replayMetadata(entry, false));
  const snapshotChannel = { ...channel, isCurrent: () => channel.isCurrent() && manager.getSessionId() === sessionId &&
    (!replay || (manager.getLeafId() ?? null) === leafId) };
  return writeHistoryArtifact(request, snapshotChannel, position, branch, replay ? entry => replayMetadata(entry, true) : entry => entry, replay);
}

async function writeHistoryArtifact(request, { directory, instance, isCurrent }, position, entries, metadata, includeEntry) {
  if (!directory || !instance || request.instance !== instance || !/^[a-f0-9-]{36}$/.test(request.id ?? ''))
    throw Error('Invalid history artifact request');
  const header = { ...position, instance, entryCount: entries.length };
  const artifact = `history-${request.id}.jsonl`;
  const path = join(directory, artifact);
  const handle = await open(path, 'wx', 0o600);
  try {
    try {
      await handle.writeFile(`${JSON.stringify(header)}\n`);
      for (const entry of entries) {
        if (!isCurrent()) throw Error('Native history artifact instance is stale');
        await handle.writeFile(`${JSON.stringify(metadata(entry))}\n`);
        if (includeEntry) await writeEntry(handle, entry, isCurrent);
      }
    } finally { await handle.close(); }
    if (!isCurrent()) throw Error('Native history position changed while creating the artifact');
    return { ...header, artifact };
  } catch (error) {
    await unlink(path).catch(cleanup => { if (cleanup.code !== 'ENOENT') throw cleanup; });
    throw error;
  }
}

export function historyPosition(manager) {
  return { sessionId: manager.getSessionId(), leafId: manager.getLeafId() ?? null };
}

export function requireIdle(session, action) {
  if (session.isBusyForSnapshot || session.isStreaming || session.queuedMessageCount > 0)
    throw Error(`Cannot ${action} while the native session is busy`);
}

export function restoredNavigation(result) {
  return { cancelled: result.cancelled === true, aborted: result.aborted === true,
    ...(result.editorText !== undefined ? { prompt: { wireText: result.editorText, ...parseAttachmentPrompt(result.editorText), images: result.editorImages ?? [] } } : {}) };
}

export function askSubmission(questions, answers) {
  if (!Array.isArray(answers) || answers.length !== questions.length) throw Error('Answers must include every original question');
  const byId = new Map();
  for (const answer of answers) {
    const id = answer.questionId ?? answer.id;
    if (byId.has(id)) throw Error('A question was answered more than once');
    byId.set(id, answer);
  }
  return { kind: 'submit', results: questions.map(question => {
    const answer = byId.get(question.id);
    if (!answer) throw Error(`Missing answer for question ${question.id}`);
    const selected = answer.selectedOptions;
    if (!Array.isArray(selected) || selected.some(label => typeof label !== 'string' || !question.options.some(o => o.label === label)) || new Set(selected).size !== selected.length)
      throw Error(`Invalid selected option for question ${question.id}`);
    if (answer.customInput != null && typeof answer.customInput !== 'string') throw Error('Custom answer must be text');
    const customInput = answer.customInput?.trim() || undefined;
    if (!question.multi && (selected.length > 1 || (selected.length && customInput) || (!selected.length && !customInput)))
      throw Error(`Question ${question.id} requires exactly one answer`);
    return { id: question.id, selectedOptions: selected, customInput,
      ...(answer.note !== undefined ? { note: answer.note } : {}),
      ...(answer.customInputImages ? { customInputImages: answer.customInputImages } : {}),
      ...(answer.noteImages ? { noteImages: answer.noteImages } : {}) };
  }) };
}

export async function reanswer(session, request) {
  requireIdle(session, 're-answer a historical Ask');
  const entry = session.sessionManager.getEntry(request.entryId);
  if (entry?.type !== 'message' || entry.message.role !== 'toolResult' || entry.message.toolName !== 'ask')
    throw Error('Selected entry is not a historical Ask result');
  // Native navigation falls through to a plain move for an unrecoverable Ask.
  // Reject before probing so a failed re-answer cannot change the current leaf.
  let ancestorId = entry.parentId, questions;
  while (ancestorId !== null) {
    const ancestor = session.sessionManager.getEntry(ancestorId);
    if (!ancestor) break;
    if (ancestor.type === 'message' && ancestor.message.role === 'assistant') {
      const call = ancestor.message.content.find(block => block.type === 'toolCall' && block.id === entry.message.toolCallId && block.name === 'ask');
      questions = call && recoverAskQuestions(call.arguments);
      break;
    }
    if (ancestor.type === 'message' && ancestor.message.role === 'user') break;
    ancestorId = ancestor.parentId;
  }
  if (!questions) throw Error('Original Ask questions are unavailable; re-answering is not possible');
  askSubmission(questions, request.answers);
  const probe = await session.navigateTree(request.entryId, { allowAskReopen: true, summarize: false });
  if (probe.cancelled) return { ...restoredNavigation(probe), ...historyPosition(session.sessionManager) };
  if (!probe.reopenAsk) throw Error('Original Ask questions are unavailable; re-answering is not possible');
  const submission = askSubmission(probe.reopenAsk.questions, request.answers);
  const ui = { askDialog: async () => submission, select: async () => { throw Error('Rich Ask submission is required'); },
    editor: async () => { throw Error('Rich Ask submission is required'); }, supportsEditor: true, notify() {} };
  const tool = new AskTool({ cwd: session.sessionManager.getCwd(), hasUI: true, settings: session.settings,
    getSessionFile: () => session.sessionFile ?? null, getSessionSpawns: () => null,
    getPlanModeState: () => session.getPlanModeState() });
  const result = await tool.execute('wawlink-history-reanswer', { questions: probe.reopenAsk.questions }, undefined, undefined,
    session.buildAskReanswerContext(ui));
  if (result.isError || result.details?.chatRedirect) throw Error('Native Ask did not produce a historical answer');
  const navigation = await session.navigateTree(request.entryId, { allowAskReopen: true, summarize: false, reanswerAskResult: result });
  await session.sessionManager.flush();
  return { ...restoredNavigation(navigation), ...historyPosition(session.sessionManager), committed: navigation.askReanswerCommitted === true };
}

// SessionManager owns the copy and artifact persistence. The native fork boundary
// is extended through recorded results, matching AgentSession's tool-batch rule;
// neither the live manager nor its current leaf is ever changed.
function completeToolBatch(manager, entryId) {
  if (!manager.getEntry(entryId)) throw Error(`Entry ${entryId} not found`);
  const answered = new Set();
  let batch;
  const branch = manager.getBranch(entryId);
  for (let index = branch.length - 1; index >= 0; index--) {
    const entry = branch[index];
    if (entry.type !== 'message') continue;
    if (entry.message.role === 'toolResult') { answered.add(entry.message.toolCallId); continue; }
    if (entry.message.role === 'assistant') batch = entry.message;
    break;
  }
  const pending = new Set((batch?.content ?? []).filter(b => b.type === 'toolCall' && !answered.has(b.id)).map(b => b.id));
  let leaf = entryId, cursor = entryId;
  while (pending.size) {
    const children = manager.getChildren(cursor);
    const result = children.findLast(e => e.type === 'message' && e.message.role === 'toolResult' && pending.has(e.message.toolCallId));
    if (result) { pending.delete(result.message.toolCallId); leaf = cursor = result.id; continue; }
    if (children.length !== 1 || children[0].type === 'message') break;
    cursor = children[0].id;
  }
  if (pending.size) throw Error('Cannot fork an incomplete native tool-call batch');
  return leaf;
}

export async function forkHistory(session, request) {
  requireIdle(session, 'fork the session');
  if (!session.sessionFile) throw Error('Cannot fork an unpersisted session');
  let leaf = completeToolBatch(session.sessionManager, request.entryId ?? session.sessionManager.getLeafId());
  if (session.extensionRunner?.hasHandlers('session_before_branch')) {
    const result = await session.extensionRunner.emit({ type: 'session_before_branch', reason: 'fork', entryId: leaf });
    if (result?.cancel) return { cancelled: true };
  }
  await session.settleInFlightMessagePersistence();
  await session.sessionManager.flush();
  requireIdle(session, 'fork the session');
  leaf = completeToolBatch(session.sessionManager, leaf);
  const copy = session.sessionManager.cloneCurrentSession();
  try {
    const destination = await mkdtemp(join(tmpdir(), 'wawlink-session-fork-'));
    copy.restoreState({ ...copy.captureState(), sessionDir: destination });
    const sessionFile = copy.createBranchedSession(leaf, { copyArtifacts: true });
    if (!sessionFile) throw Error('Native session is not persisted');
    await copy.flush();
    return { sessionFile, sessionId: copy.getSessionId(), sourceSessionFile: session.sessionFile, entryId: leaf };
  } finally { await copy.close(); }
}
