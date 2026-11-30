const run = document.getElementById('live-run');
const frame = document.getElementById('live-frame');
run.addEventListener('click', () => {
  // Download the Android snapshot only after the visitor starts the app.
  // Vetro's catalog installs the checked release APK and opens its activity.
  const url = new URL('vetro/app/', location.href);
  url.searchParams.set('catalog', '../../catalog.json');
  url.searchParams.set('app', 'archivebox');
  url.searchParams.set('gateway', 'https://status.archivebox.io/vetro/relay');
  url.searchParams.set('manifest', 'https://status.archivebox.io/vetro/aosp/android-15.0.0_r36-BP1A.250505.005.D1-f08b79e/manifest.json');
  frame.src = url.href;
  frame.hidden = false;
  document.getElementById('live-start').hidden = true;
  frame.focus();
}, { once: true });
