package com.newoether.agora.api

import android.util.Base64
import com.newoether.agora.sandbox.SandboxManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Runs the `onion_bridge.py` helper inside the Local Sandbox.
 *
 * The helper is the only part of the app that talks to Tor: it goes through the user's own
 * SOCKS proxy (Orbot by default), so the app never opens a Tor circuit itself and never asks
 * for Tor privileges. `socks5h` is used deliberately — `socks5` would resolve DNS locally and
 * leak the very queries the user is trying to keep inside Tor.
 */
internal class OnionBridge(private val sandbox: SandboxManager) {

    /** Result of one bridge call; already the JSON the tool will return. */
    data class Payload(val json: String)

    suspend fun search(query: String, maxResults: Int, proxy: String): Payload =
        run("search", query, maxResults.toString(), proxy)

    suspend fun fetch(url: String, maxChars: Int, proxy: String): Payload =
        run("fetch", url, maxChars.toString(), proxy)

    private suspend fun run(mode: String, value: String, second: String, proxy: String): Payload {
        if (!sandbox.isAvailable()) return errorJson("sandbox_unavailable", "Local Sandbox is not installed.")

        val writeError = runCatching {
            sandbox.fileWrite(SCRIPT_PATH, SCRIPT, "")
                ?: sandbox.fileWrite(BOOTSTRAP_PATH, BOOTSTRAP_SCRIPT, "")
        }.getOrNull()
        if (writeError != null) return errorJson("bridge_write_failed", writeError)

        val probe = runCatching {
            sandbox.executeCommand(DEPENDENCY_PROBE, "", PROBE_TIMEOUT_MS)
        }.getOrNull()
        if (probe == null || probe.exitCode != 0) {
            runCatching {
                sandbox.startJob("sh $BOOTSTRAP_PATH", "", INSTALL_TIMEOUT_MS, "Install curl_cffi for Tor")
            }
            return errorJson(
                "dependency_installing",
                "curl_cffi is being installed in the Local Sandbox. Retry in about a minute.",
            )
        }

        val encodedValue = Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val encodedSecond = Base64.encodeToString(second.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val encodedProxy = Base64.encodeToString(proxy.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = "python3 $SCRIPT_PATH $mode $encodedValue $encodedSecond $encodedProxy"

        val result = runCatching {
            sandbox.executeCommand(command, "", REQUEST_TIMEOUT_MS)
        }.getOrNull() ?: return errorJson("bridge_no_run", "The onion bridge did not run.")

        val payload = result.stdout.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith("{") && it.endsWith("}") }
            ?: return errorJson(
                "bridge_no_json",
                "No JSON from the onion bridge (exit ${result.exitCode}): " +
                    (result.stderr.ifBlank { result.stdout }).take(240),
            )

        // Keep the bridge honest: malformed payloads must not become a fake success.
        runCatching { Json.parseToJsonElement(payload).jsonObject }
            .getOrNull() ?: return errorJson("bridge_bad_json", payload.take(240))
        return Payload(payload)
    }

    private fun errorJson(code: String, message: String): Payload =
        Payload(
            """{"type":"onion","error":"${code}","message":${JsonPrimitive(message)}}""",
        )

    private companion object {
        const val SCRIPT_PATH = "/home/agora/.agora/onion_bridge.py"
        const val BOOTSTRAP_PATH = "/home/agora/.agora/bootstrap_search.sh"
        const val DEPENDENCY_PROBE = "python3 -c 'import curl_cffi'"
        const val PROBE_TIMEOUT_MS = 20_000
        const val INSTALL_TIMEOUT_MS = 600_000
        // Tor is slow by design: circuit setup plus an onion round trip easily exceeds the
        // 60s budget of the clearnet tools, so onion calls get their own budget.
        const val REQUEST_TIMEOUT_MS = 180_000

        /** Same bootstrap the DDG bridge uses: community repo, py3-pip, ensurepip, then curl_cffi. */
        val BOOTSTRAP_SCRIPT = """
            set -u
            if python3 -m pip --version >/dev/null 2>&1; then
              python3 -m pip install --quiet --disable-pip-version-check \
                --break-system-packages curl_cffi && exit 0
            fi
            if command -v apk >/dev/null 2>&1; then
              ver=${'$'}(cut -d. -f1,2 /etc/alpine-release 2>/dev/null || echo 3.21)
              repo="/v${'$'}{ver}/community"
              grep -q "${'$'}repo" /etc/apk/repositories 2>/dev/null || \
                echo "https://dl-cdn.alpinelinux.org/alpine${'$'}repo" >> /etc/apk/repositories
              apk update >/dev/null 2>&1 || true
              apk add --no-cache py3-pip >/dev/null 2>&1 || true
            fi
            python3 -m pip --version >/dev/null 2>&1 || python3 -m ensurepip --upgrade >/dev/null 2>&1 || true
            python3 -m pip install --quiet --disable-pip-version-check \
              --break-system-packages curl_cffi
        """.trimIndent()

        val SCRIPT = """
            import base64
            import json
            import re
            import sys
            import urllib.parse
            from html.parser import HTMLParser

            AHMIA_ONION = "http://juhanurmihxlp77nkq76byazcldy2hlmovfu2epvl5ankdibsot4csyd.onion/search/"
            AHMIA_CLEAR = "https://ahmia.fi/search/"
            ONIONLAND = "https://onionland.io/search"


            def b64(value):
                return base64.b64decode(value).decode("utf-8", "replace")


            def text_of(raw):
                raw = re.sub(r"<script[\s\S]*?</script>", " ", raw, flags=re.I)
                raw = re.sub(r"<style[\s\S]*?</style>", " ", raw, flags=re.I)
                raw = re.sub(r"<[^>]+>", " ", raw)
                raw = raw.replace("&amp;", "&").replace("&quot;", '"')
                raw = raw.replace("&#x27;", "'").replace("&#39;", "'")
                raw = raw.replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                raw = raw.replace("&hellip;", "…")
                return re.sub(r"\s+", " ", raw).strip()


            def parse_results(html, limit):
                # Ahmia and Onionland both wrap results in anchors whose class mentions
                # "result" or "title"; anything else is a navigation link, not a result.
                out = []
                for match in re.finditer(r'<a\s([^>]*)>([\s\S]*?)</a>', html):
                    attrs = match.group(1)
                    href_match = re.search(r'href=["\']([^"\']+)["\']', attrs)
                    class_match = re.search(r'class=["\']([^"\']*)["\']', attrs)
                    if not href_match or not class_match:
                        continue
                    classes_l = class_match.group(1).lower()
                    if "result" not in classes_l and "title" not in classes_l:
                        continue
                    url = href_match.group(1)
                    title = text_of(match.group(2))
                    if not title or not url:
                        continue
                    if url.startswith("//"):
                        url = "http:" + url
                    out.append({"title": title, "url": url, "description": ""})
                    if len(out) >= limit:
                        break
                if out:
                    return out
                # Fallback for Ahmia's minimal theme: plain result list items.
                for match in re.finditer(
                    r'<a\s[^>]*class="[^"]*(?:result|title)[^"]*"[^>]*>([\s\S]*?)</a>',
                    html,
                ):
                    title = text_of(match.group(1))
                    if title:
                        out.append({"title": title, "url": "", "description": ""})
                    if len(out) >= limit:
                        break
                return out


            def run_search(query, limit, session):
                endpoints = [
                    (AHMIA_ONION, {"q": query}),
                    (AHMIA_CLEAR, {"q": query}),
                    (ONIONLAND, {"q": query}),
                ]
                errors = []
                for url, params in endpoints:
                    try:
                        response = session.get(url, params=params, timeout=90)
                        if response.status_code != 200:
                            errors.append(f"{url}: HTTP {response.status_code}")
                            continue
                        results = parse_results(response.text, limit)
                        if results:
                            return {"type": "onion_search", "query": query, "source": url,
                                    "results": results}
                        errors.append(f"{url}: no parsable results")
                    except Exception as exc:
                        errors.append(f"{url}: {exc}")
                return {"type": "onion_search", "query": query, "error": "all_endpoints_failed",
                        "message": "; ".join(errors)[:600], "results": []}


            def run_fetch(url, max_chars, session):
                try:
                    response = session.get(url, timeout=90)
                    if response.status_code != 200:
                        return {"type": "onion_web_fetch", "url": url,
                                "error": "http_error", "message": f"HTTP {response.status_code}"}
                    text = text_of(response.text)
                    return {"type": "onion_web_fetch", "url": url,
                            "text": text[:max_chars],
                            "truncated": len(text) > max_chars,
                            "totalChars": len(text)}
                except Exception as exc:
                    return {"type": "onion_web_fetch", "url": url,
                            "error": "fetch_error", "message": str(exc)[:400]}


            def main():
                mode = sys.argv[1]
                value = b64(sys.argv[2])
                second = b64(sys.argv[3])
                proxy = b64(sys.argv[4]) or "localhost:9050"
                proxies = {"http": "socks5h://" + proxy, "https": "socks5h://" + proxy}
                from curl_cffi import requests
                session = requests.Session(impersonate="chrome", proxies=proxies)
                if mode == "search":
                    payload = run_search(value, int(second), session)
                else:
                    payload = run_fetch(value, int(second), session)
                print(json.dumps(payload))


            if __name__ == "__main__":
                main()
        """.trimIndent()
    }
}
