import {serveKernel} from '@wasmdroid/js/core/worker-serve.ts';
import {extendDevices} from '@wasmdroid/js/core/devices.ts';
import {spawnWebCpu, webCpuBlock} from '@wasmdroid/js/web/cpu.ts';
import {webDevices} from '@wasmdroid/js/web/devices.ts';
import {opfsFrontReader} from '@wasmdroid/js/web/opfs.ts';
import {localNetwork} from './network.js';

// The existing SDK device registry keeps the four CPU workers and GPU host
// transport intact. A transferred port replaces only the demo server route.
addEventListener('message', function attach({data, ports}) {
  if (data.type !== 'gateway-port') return;
  removeEventListener('message', attach);
  const devices = extendDevices(webDevices, {backends: {
    wisp: (spec, context) => localNetwork(webDevices.backends.wisp(spec, context), ports[0]),
  }});
  serveKernel({
    post: (message, transfer) => postMessage(message, transfer ?? []),
    listen: handler => addEventListener('message', event => handler(event.data)),
  }, {devices, spawnCpu: spawnWebCpu, whyNoCpus: () => webCpuBlock(), openFront: opfsFrontReader});
  postMessage({type: 'gateway-attached'});
});
