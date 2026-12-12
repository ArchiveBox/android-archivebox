// Only the demo hostname stays inside this tab. Other Android traffic uses
// WasmDroid's normal Wisp backend, including its snapshot DNS table.
export function localNetwork(upstream, port) {
  const address = '198.51.100.1';
  const addresses = new Set([address, 'live.archivebox.io']);
  const streams = new Map();
  let next = 1;
  port.onmessage = ({data}) => {
    const stream = streams.get(data.id);
    if (!stream) return;
    if (data.type === 'connected') stream.events.onConnect();
    if (data.type === 'data') stream.events.onData(data.bytes);
    if (data.type === 'drain') { stream.buffered -= data.bytes; stream.events.onDrain(); }
    if (data.type === 'end') stream.events.onEnd();
    if (data.type === 'close') {
      streams.delete(data.id);
      stream.events.onClose(data.error ? new Error(data.error) : null);
    }
  };
  return {
    ...upstream,
    restoreState(state) {
      upstream.restoreState(state);
      // Older prepared phones may have cached this name in Wisp DNS.
      for (const [name, ip] of state.names ?? []) if (name === "live.archivebox.io") addresses.add(`${ip >>> 24}.${(ip >>> 16) & 255}.${(ip >>> 8) & 255}.${ip & 255}`);
    },
    lookup: name => name.toLowerCase().replace(/\.$/, '') === 'live.archivebox.io'
      ? Promise.resolve([address]) : upstream.lookup(name),
    connect(destination, events) {
      if (!addresses.has(destination.host)) return upstream.connect(destination, events);
      const id = next++;
      const stream = {events, buffered: 0};
      streams.set(id, stream);
      port.postMessage({type: 'connect', id, port: destination.port});
      return {
        write(bytes) { stream.buffered += bytes.length; port.postMessage({type: 'data', id, bytes}); },
        end() { port.postMessage({type: 'end', id}); },
        destroy() { streams.delete(id); port.postMessage({type: 'close', id}); },
        pause() { port.postMessage({type: 'pause', id}); },
        resume() { port.postMessage({type: 'resume', id}); },
        get buffered() { return stream.buffered; },
      };
    },
    close() {
      for (const id of streams.keys()) port.postMessage({type: 'close', id});
      streams.clear();
      port.close();
      upstream.close();
    },
  };
}
