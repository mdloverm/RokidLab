
let inkResponseDb;
let inkResponseSweep;
const inkResponseOwnerProbes = new Map();
function inkResponseDatabase() {
  if (!inkResponseDb) {
    inkResponseDb = new Promise((resolve, reject) => {
      const request = indexedDB.open('ink-wx-response-spool-v1', 2);
      request.onupgradeneeded = () => {
        if (!request.result.objectStoreNames.contains('chunks')) request.result.createObjectStore('chunks');
        if (!request.result.objectStoreNames.contains('sessions')) request.result.createObjectStore('sessions');
      };
      request.onsuccess = () => {
        const db = request.result;
        db.onversionchange = () => { db.close(); inkResponseDb = undefined; };
        db.onclose = () => { inkResponseDb = undefined; };
        resolve(db);
      };
      request.onerror = () => reject(request.error);
      request.onblocked = () => reject(new Error('response storage is blocked'));
    }).catch(error => { inkResponseDb = undefined; throw error; });
  }
  return inkResponseDb;
}
function inkResponseRemove(db, id) {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(['chunks', 'sessions'], 'readwrite');
    tx.objectStore('chunks').delete(IDBKeyRange.bound([id, 0], [id, Number.MAX_SAFE_INTEGER]));
    tx.objectStore('sessions').delete(id);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error || new Error('response storage cleanup aborted'));
  });
}
async function inkResponseReclaim(id) {
  let delay = 100;
  for (;;) {
    try { await inkResponseRemove(await inkResponseDatabase(), id); return; }
    catch (error) {
      console.warn('Failed to remove temporary response; retrying', error);
      await new Promise(resolve => setTimeout(resolve, delay));
      delay = Math.min(delay * 2, 30000);
    }
  }
}
// An open marker connection is an ownership lock supported by IndexedDB
// itself. Deleting its database is blocked while the owner is alive; a crash
// closes the connection, allowing a later realm to reclaim its response.
function inkResponseOwnerName(id) { return 'ink-wx-response-owner-v1-' + id; }
function inkResponseOpenOwner(id) {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(inkResponseOwnerName(id));
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}
function inkResponseRemoveOwner(id) {
  return new Promise((resolve, reject) => {
    const request = indexedDB.deleteDatabase(inkResponseOwnerName(id));
    request.onsuccess = () => resolve(true);
    request.onblocked = () => resolve(false);
    request.onerror = () => reject(request.error);
  });
}
function inkResponseProbeOwner(id) {
  if (inkResponseOwnerProbes.has(id)) return inkResponseOwnerProbes.get(id);
  // A blocked deletion cannot be cancelled. Keep a single probe per owner and
  // let its eventual success reclaim the data when that owner's realm exits.
  // Another realm may already have a blocked probe, so queued requests also
  // need a bounded wait; timeout never authorizes deletion of response data.
  let resolveProbe;
  const probe = new Promise(resolve => { resolveProbe = resolve; });
  inkResponseOwnerProbes.set(id, probe);
  const timer = setTimeout(resolveProbe, 50);
  const request = indexedDB.deleteDatabase(inkResponseOwnerName(id));
  request.onblocked = () => { clearTimeout(timer); resolveProbe(); };
  request.onerror = () => {
    clearTimeout(timer);
    inkResponseOwnerProbes.delete(id);
    resolveProbe();
  };
  request.onsuccess = () => {
    clearTimeout(timer);
    inkResponseReclaim(id).finally(() => {
      inkResponseOwnerProbes.delete(id);
      resolveProbe();
    });
  };
  return probe;
}
export async function inkResponseSpoolSweep() {
  const db = await inkResponseDatabase();
  let after;
  for (;;) {
    const ids = await new Promise((resolve, reject) => {
      const tx = db.transaction('sessions', 'readonly');
      const ids = [];
      const range = after === undefined ? undefined : IDBKeyRange.lowerBound(after, true);
      const request = tx.objectStore('sessions').openKeyCursor(range);
      request.onsuccess = () => {
        const cursor = request.result;
        if (cursor) { ids.push(cursor.key); if (ids.length < 64) cursor.continue(); }
      };
      tx.oncomplete = () => resolve(ids);
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error || new Error('response storage scan aborted'));
    });
    if (ids.length === 0) break;
    after = ids[ids.length - 1];
    await Promise.all(ids.map(id => inkResponseProbeOwner(id)));
  }
}
export async function inkResponseSpoolOpen(id, signal) {
  const db = await inkResponseDatabase();
  if (!inkResponseSweep) inkResponseSweep = inkResponseSpoolSweep().catch(error => {
    console.warn('Failed to clean up temporary response storage', error);
    inkResponseSweep = undefined;
  });
  if (signal && signal.aborted) throw new DOMException('Aborted', 'AbortError');
  const owner = await inkResponseOpenOwner(id);
  const spool = { db, id, next: 0, length: 0, owner, signal };
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction('sessions', 'readwrite');
      inkResponseAbortTransaction(tx, signal);
      tx.objectStore('sessions').put(true, id);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error || new Error('response storage session aborted'));
    });
  } catch (error) {
    owner.close();
    await inkResponseRemoveOwner(id);
    throw error;
  }
  return spool;
}
function inkResponseAbortTransaction(tx, signal) {
  if (!signal) return;
  const abort = () => { try { tx.abort(); } catch (_) {} };
  if (signal.aborted) abort();
  else {
    signal.addEventListener('abort', abort, { once: true });
    tx.addEventListener('complete', () => signal.removeEventListener('abort', abort), { once: true });
    tx.addEventListener('abort', () => signal.removeEventListener('abort', abort), { once: true });
  }
}
export function inkResponseSpoolAppend(spool, bytes) {
  return new Promise((resolve, reject) => {
    if (spool.signal && spool.signal.aborted) throw new DOMException('Aborted', 'AbortError');
    const tx = spool.db.transaction('chunks', 'readwrite');
    inkResponseAbortTransaction(tx, spool.signal);
    tx.objectStore('chunks').put(bytes, [spool.id, spool.next++]);
    spool.length += bytes.byteLength;
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error || new Error('response storage write aborted'));
  });
}
export function inkResponseSpoolRead(spool) {
  return new Promise((resolve, reject) => {
    if (spool.signal && spool.signal.aborted) throw new DOMException('Aborted', 'AbortError');
    const out = new Uint8Array(spool.length);
    let offset = 0;
    const tx = spool.db.transaction('chunks', 'readonly');
    inkResponseAbortTransaction(tx, spool.signal);
    const range = IDBKeyRange.bound([spool.id, 0], [spool.id, Number.MAX_SAFE_INTEGER]);
    const request = tx.objectStore('chunks').openCursor(range);
    request.onsuccess = () => {
      const cursor = request.result;
      if (cursor) { out.set(cursor.value, offset); offset += cursor.value.byteLength; cursor.continue(); }
    };
    tx.oncomplete = () => offset === out.length ? resolve(out) : reject(new Error('response storage is incomplete'));
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error || new Error('response storage read aborted'));
  });
}
export function inkResponseSpoolReadChunk(spool, index) {
  return new Promise((resolve, reject) => {
    if (spool.signal && spool.signal.aborted) throw new DOMException('Aborted', 'AbortError');
    const tx = spool.db.transaction('chunks', 'readonly');
    inkResponseAbortTransaction(tx, spool.signal);
    const request = tx.objectStore('chunks').get([spool.id, index]);
    tx.oncomplete = () => request.result === undefined ? reject(new Error('response storage is incomplete')) : resolve(request.result);
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error || new Error('response storage read aborted'));
  });
}
export async function inkResponseSpoolRemove(spool) {
  try { await inkResponseReclaim(spool.id); }
  finally {
    spool.owner.close();
    await inkResponseRemoveOwner(spool.id);
  }
}
