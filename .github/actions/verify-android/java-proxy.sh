#!/usr/bin/env bash
set -euo pipefail

# sdkmanager uses the shared HTTPS_PROXY itself, but still needs Java trust.
# Gradle also needs explicit JVM proxy properties for HTTP and HTTPS.
test -s "${ARCHIVEBOX_PROXY_CA_CERT:?Missing archivebox-proxy CA}"
proxy_options=$(node <<'JS'
try {
  const proxy = new URL(process.env.HTTPS_PROXY);
  if (proxy.protocol !== 'http:' || proxy.username || proxy.password ||
      proxy.pathname !== '/' || proxy.search || proxy.hash) throw new Error();
  const port = proxy.port || '80';
  console.log(`-Dhttp.proxyHost=${proxy.hostname} -Dhttp.proxyPort=${port} -Dhttps.proxyHost=${proxy.hostname} -Dhttps.proxyPort=${port}`);
} catch {
  console.error('Missing or invalid archivebox-proxy HTTP endpoint.');
  process.exit(1);
}
JS
)

# Match the capture job: add only the public proxy certificate to a job-local
# copy of the JDK's normal roots. Don't change the SDK or system trust store.
java_home=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')
trust_store=$(mktemp "$RUNNER_TEMP/archivebox-sdk-cacerts.XXXXXX")
cat "$java_home/lib/security/cacerts" > "$trust_store"
"$java_home/bin/keytool" -importcert -noprompt -storepass changeit   -alias archivebox-ci-proxy -file "$ARCHIVEBOX_PROXY_CA_CERT" -keystore "$trust_store"
"$java_home/bin/keytool" -list -storepass changeit   -alias archivebox-ci-proxy -keystore "$trust_store" > /dev/null
printf 'JAVA_TOOL_OPTIONS=%s\n' "${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Djavax.net.ssl.trustStore=\"$trust_store\" $proxy_options" >> "$GITHUB_ENV"
