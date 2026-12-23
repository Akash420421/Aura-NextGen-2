package com.example.gemini.data.agent.aimode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI

data class SearchModel(
    val id: String,
    val label: String,
    val subtitle: String = ""
)

data class SearchSource(
    val title: String,
    val url: String
)

data class SearchImage(
    val url: String,
    val alt: String = ""
)

data class SearchDelta(
    val text: String,
    val done: Boolean,
    val error: String? = null,
    val captcha: Boolean = false,
    val replace: Boolean = false,
    val turnId: Long = 0L
)

data class SearchThoughtUpdate(
    val text: String,
    val done: Boolean = false,
    val turnId: Long = 0L
)

data class SearchSourcesEvent(
    val items: List<SearchSource>,
    val turnId: Long = 0L
)

data class SearchImagesEvent(
    val items: List<SearchImage>,
    val turnId: Long = 0L
)

data class SearchScriptResult(
    val ok: Boolean,
    val error: String? = null,
    val busy: Boolean = false,
    val pending: Boolean = false,
    val captcha: Boolean = false
)

/** Parsed bridge event pushed from the hidden Google Search AI Mode tab. */
sealed interface SearchBridgeEvent {
    data class Delta(val delta: SearchDelta) : SearchBridgeEvent
    data class Thought(val update: SearchThoughtUpdate) : SearchBridgeEvent
    data class Sources(val items: List<SearchSource>) : SearchBridgeEvent
    data class Images(val items: List<SearchImage>) : SearchBridgeEvent
    data object Done : SearchBridgeEvent
    data class Error(val message: String, val captcha: Boolean = false) : SearchBridgeEvent
}

/**
 * Pure, self-contained JavaScript builders and tolerant JSON parsers for driving
 * Google Search AI Mode (`https://www.google.com/search?udm=50`) in a hidden desktop WebView.
 *
 * Verified live DOM selectors (`g_ai_desktop.html` & `rns18c_0.json`):
 * - Composer: `textarea.ITIRGe`, `textarea[placeholder="Ask anything"]`
 * - Turn root: `[data-xid="aim-mars-turn-root"]`
 * - Controls: `aria-label="Send"`, `aria-label="Stop"`, `aria-label="New thread"`,
 *   `aria-label="AI Mode history"`, `aria-label="Add files, tools, and select a model"`
 * - Tools: `Create images` (`imgn=1`), `Canvas` (`rc=1`), `Task Agent`
 */
object SearchPageScript {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * AI Mode models. Note: `Hydrogen • Default` is verified in the logged-in desktop snapshot;
     * Helium/Neon/Carbon may vary by Google account tier and region.
     */
    val staticModels: List<SearchModel> = listOf(
        SearchModel("hydrogen", "Hydrogen (Default)", "All-around reasoning"),
        SearchModel("helium", "Helium", "Everyday help (account-dependent)"),
        SearchModel("neon", "Neon", "Deeper analysis (account-dependent)"),
        SearchModel("carbon", "Carbon", "Most complex work (account-dependent)")
    )

    fun isCaptchaOrSorryUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        val uri = runCatching { URI(url.trim()) }.getOrNull()
        if (uri != null) {
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path?.lowercase().orEmpty()
            val isGoogle = host.isEmpty() || isGoogleHostDomain(host)
            return isGoogle && (path == "/sorry" || path.startsWith("/sorry/"))
        }
        return lower.contains("google.com/sorry") || lower.contains("/sorry/index") || lower.contains("/sorry?")
    }

    private fun isGoogleHostDomain(host: String): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        val parts = h.split('.')
        if (parts.size < 2) return false
        val last = parts.last()
        return (parts[parts.size - 2] == "google" && (last.length == 2 || last == "com" || last == "cat")) ||
            (parts.size >= 3 && parts[parts.size - 3] == "google" &&
                parts[parts.size - 2] in setOf("co", "com", "org", "net", "gov", "ac") &&
                last.length == 2)
    }

    /** Strictly validates a Google Search host (blocks attacker URLs, accounts sign-in, and `/sorry/` CAPTCHA). */
    fun isGoogleSearchHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        if (!isGoogleHostDomain(host)) return false
        if (host == "accounts.google.com" || host.startsWith("accounts.") || host.contains(".accounts.")) return false
        return !isCaptchaOrSorryUrl(url)
    }

    private fun jsString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Installs `window.__auraSearchBridge` queue so Kotlin polls events safely without native addJavascriptInterface. */
    fun bridgeInitScript(): String = """
        (function() {
          window.__auraSearchEvents = window.__auraSearchEvents || [];
          window.__auraSearchState = window.__auraSearchState || { armed: false, baselineTurns: 0, baselineText: '' };
          if (!window.__auraSearchBridge) {
            window.__auraSearchBridge = {
              push: function(ev) {
                try {
                  window.__auraSearchEvents.push(ev);
                  if (window.__auraSearchEvents.length > 400) {
                    window.__auraSearchEvents.splice(0, window.__auraSearchEvents.length - 400);
                  }
                } catch (_) {}
              },
              onDelta: function(text, replace) { this.push({ type: 'delta', text: String(text || ''), done: false, replace: Boolean(replace) }); },
              onThought: function(text, done) { this.push({ type: 'thought', text: String(text || ''), done: Boolean(done) }); },
              onSources: function(items) { this.push({ type: 'sources', items: items || [] }); },
              onImages: function(items) { this.push({ type: 'images', items: items || [] }); },
              onError: function(msg, captcha) { this.push({ type: 'error', message: String(msg || 'Unknown error'), captcha: Boolean(captcha) }); },
              onDone: function() { this.push({ type: 'done' }); }
            };
          }
          return 'ok';
        })();
    """.trimIndent()

    fun drainEventsScript(): String = """
        (function() {
          var q = window.__auraSearchEvents;
          if (!Array.isArray(q) || q.length === 0) return '[]';
          var out = q.splice(0, q.length);
          return JSON.stringify(out);
        })();
    """.trimIndent()

    fun captureAliveScript(): String = """
        (function() {
          var st = window.__auraSearchState;
          return (st && st.armed) ? '1' : '0';
        })();
    """.trimIndent()

    fun disarmCaptureScript(): String = """
        (function() {
          if (window.__auraSearchState) window.__auraSearchState.armed = false;
          if (window.__auraSearchTimer) { clearInterval(window.__auraSearchTimer); window.__auraSearchTimer = null; }
          if (window.__auraSearchObserver) { try { window.__auraSearchObserver.disconnect(); } catch (_) {} window.__auraSearchObserver = null; }
          return 'ok';
        })();
    """.trimIndent()

    /** Checks for Google verification / CAPTCHA without ever attempting to interact with or bypass it. */
    private fun captchaGuardJs(): String = """
        if (/\/sorry\//i.test(location.href) || document.querySelector('#g-recaptcha-response, .g-recaptcha, iframe[src*="recaptcha"]')) {
          return JSON.stringify({ ok: false, captcha: true, error: 'Google verification (CAPTCHA) required — open Search in browser to complete.' });
        }
    """.trimIndent()

    /** Fills the AI Mode `<textarea>` composer and records baseline turn count before submit. */
    fun sendScript(prompt: String): String = """
        (function() {
          try {
            ${captchaGuardJs()}
            if (document.querySelector('button[aria-label="Stop"]')) {
              return JSON.stringify({ ok: false, busy: true, error: 'AI Mode is still replying.' });
            }
            var box = document.querySelector('textarea.ITIRGe') ||
                      document.querySelector('textarea[placeholder*="Ask anything"]') ||
                      document.querySelector('textarea[aria-label*="Ask"]') ||
                      document.querySelector('textarea');
            if (!box) {
              return JSON.stringify({ ok: false, error: 'AI Mode composer not found on page.' });
            }
            var turns = document.querySelectorAll('[data-xid="aim-mars-turn-root"], [data-tr-rsts]');
            var fallbackRoot = document.querySelector('main, #search, #rso');
            window.__auraSearchEvents = [];
            window.__auraSearchState = window.__auraSearchState || {};
            window.__auraSearchState.baselineTurns = turns.length;
            window.__auraSearchState.lastTurnEl = turns.length > 0 ? turns[turns.length - 1] : null;
            window.__auraSearchState.baselineFallbackText = fallbackRoot ? String(fallbackRoot.textContent || '').trim() : '';
            window.__auraSearchState.baselineText = String(document.body && document.body.textContent || '').length;
            window.__auraSearchState.armed = true;
            window.__auraSearchState.lastText = '';
            window.__auraSearchState.lastThought = '';
            window.__auraSearchState.sentSources = '';
            window.__auraSearchState.sentImages = '';
            window.__auraSearchState.stableTicks = 0;
            window.__auraSearchState.startedAt = Date.now();
            window.__auraSearchState.turnSeq = (window.__auraSearchState.turnSeq || 0) + 1;
            window.__auraSearchState.rearmed = false;
            window.__auraSearchState.prevLastText = turns.length > 0 ? String(turns[turns.length - 1].textContent || '').trim() : '';
            box.focus();
            var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
            if (setter && setter.set) { setter.set.call(box, ${jsString(prompt)}); }
            else { box.value = ${jsString(prompt)}; }
            box.dispatchEvent(new Event('input', { bubbles: true }));
            box.dispatchEvent(new Event('change', { bubbles: true }));
            return JSON.stringify({ ok: true, baselineTurns: turns.length, prevLastText: window.__auraSearchState.prevLastText.slice(0, 1200) });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Submits the prepared prompt via Send button or Enter keydown. */
    fun submitScript(): String = """
        (function() {
          try {
            ${captchaGuardJs()}
            var btn = document.querySelector('button[aria-label="Send"]') ||
                      document.querySelector('button[type="submit"]');
            if (btn && !btn.disabled) {
              btn.click();
              return JSON.stringify({ ok: true });
            }
            var box = document.querySelector('textarea.ITIRGe') || document.querySelector('textarea');
            if (!box) return JSON.stringify({ ok: false, error: 'Composer missing at submit.' });
            box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
            box.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
            return JSON.stringify({ ok: true, pending: !btn });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Re-arms capture after a full-page navigation reset while preserving pre-submit baseline to skip old turns. */
    fun rearmCaptureScript(baselineTurns: Int = 0, prevLastText: String = ""): String = """
        (function() {
          window.__auraSearchEvents = window.__auraSearchEvents || [];
          window.__auraSearchState = {
            armed: true,
            rearmed: true,
            baselineTurns: ${baselineTurns.coerceAtLeast(0)},
            prevLastText: ${jsString(prevLastText.take(1200))},
            lastTurnEl: null,
            baselineFallbackText: '',
            lastText: '',
            lastThought: '',
            sentSources: '',
            sentImages: '',
            stableTicks: 0,
            startedAt: Date.now(),
            turnSeq: ((window.__auraSearchState && window.__auraSearchState.turnSeq) || 0) + 1
          };
          return 'ok';
        })();
    """.trimIndent()

    /** Installs a MutationObserver + polling loop capturing deltas, thinking steps, source chips, and generated images. */
    fun captureScript(): String = """
        (function() {
          try {
            if (!window.__auraSearchBridge) return 'no_bridge';
            if (window.__auraSearchTimer) { clearInterval(window.__auraSearchTimer); window.__auraSearchTimer = null; }
            if (window.__auraSearchObserver) { try { window.__auraSearchObserver.disconnect(); } catch (_) {} }

            var SKIP_TAGS = { BUTTON: 1, NAV: 1, SCRIPT: 1, STYLE: 1, TEXTAREA: 1, SVG: 1, NOSCRIPT: 1, TEMPLATE: 1 };
            var BLOCK_TAGS = { P: 1, DIV: 1, LI: 1, H1: 1, H2: 1, H3: 1, H4: 1, H5: 1, H6: 1, TR: 1, PRE: 1, BLOCKQUOTE: 1, SECTION: 1, ARTICLE: 1, HEADER: 1, FOOTER: 1, BR: 1 };

            function isHiddenEl(el) {
              if (!el || el.nodeType !== 1) return false;
              if (el.hasAttribute && (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true')) return true;
              if (typeof window.getComputedStyle === 'function') {
                try {
                  var cs = window.getComputedStyle(el);
                  if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return true;
                } catch (_) {}
              }
              return false;
            }

            function extractCleanText(node) {
              if (!node) return '';
              if (!node.childNodes || node.childNodes.length === 0) {
                if (node.nodeType === 3) return String(node.nodeValue || '');
                return String(node.innerText || node.textContent || '');
              }
              var out = [];
              function walk(n) {
                if (!n) return;
                if (n.nodeType === 3) {
                  var v = String(n.nodeValue || '');
                  if (v) out.push(v);
                  return;
                }
                if (n.nodeType !== 1) return;
                var tag = String(n.tagName || '').toUpperCase();
                if (SKIP_TAGS[tag] || isHiddenEl(n)) return;
                if (tag === 'BR') { out.push('\n'); return; }
                var isBlock = Boolean(BLOCK_TAGS[tag]);
                if (isBlock && out.length > 0 && out[out.length - 1] !== '\n') out.push('\n');
                var kids = n.childNodes;
                if (kids && kids.length > 0) {
                  for (var i = 0; i < kids.length; i++) walk(kids[i]);
                } else if (n.textContent) {
                  out.push(String(n.textContent));
                }
                if (isBlock && out.length > 0 && out[out.length - 1] !== '\n') out.push('\n');
              }
              walk(node);
              return out.join('').replace(/[ \t]+\n/g, '\n').replace(/\n[ \t]+/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
            }

            function extractResponse() {
              var st = window.__auraSearchState;
              if (!st || !st.armed) return;
              if (/\/sorry\//i.test(location.href) || document.querySelector('#g-recaptcha-response, .g-recaptcha, iframe[src*="recaptcha"]')) {
                st.armed = false;
                window.__auraSearchBridge.onError('Google verification (CAPTCHA) required — open Search in browser to complete.', true);
                window.__auraSearchBridge.onDone();
                return;
              }
              var turns = document.querySelectorAll('[data-xid="aim-mars-turn-root"], [data-tr-rsts]');
              var hasNewTurn = false;
              var target = null;
              if (turns.length > 0) {
                var latest = turns[turns.length - 1];
                var isNewCount = turns.length > (st.baselineTurns || 0);
                var isNewNode = Boolean(st.lastTurnEl && latest !== st.lastTurnEl);
                var latestPreview = String(latest.textContent || '').trim().slice(0, 1200);
                var isDifferentAfterReload = Boolean(st.rearmed && (st.baselineTurns || 0) > 0 && latestPreview && latestPreview !== (st.prevLastText || ''));
                if (isNewCount || isNewNode || isDifferentAfterReload) {
                  hasNewTurn = true;
                  target = latest;
                }
              } else {
                target = document.querySelector('main, #search, #rso');
              }

              var stopBtn = document.querySelector('button[aria-label="Stop"]');
              var isBusy = Boolean(stopBtn && stopBtn.offsetParent !== null);

              var rawText = '';
              if (target && (hasNewTurn || turns.length === 0)) {
                // Thinking / search progress hints
                var progressEl = target.querySelector ? target.querySelector('[aria-live="polite"], [data-testid*="progress"], .thinking, .searching') : null;
                var progressText = progressEl ? String(progressEl.innerText || progressEl.textContent || '').trim().slice(0, 400) : '';
                if (progressText && progressText !== st.lastThought) {
                  st.lastThought = progressText;
                  window.__auraSearchBridge.onThought(progressText, !isBusy);
                }

                rawText = extractCleanText(target);
                if (turns.length === 0 && rawText && st.baselineFallbackText && rawText === st.baselineFallbackText) {
                  rawText = '';
                }
              }

              if (rawText && rawText !== st.lastText) {
                var isAppend = Boolean(st.lastText && rawText.startsWith(st.lastText));
                var delta = isAppend ? rawText.slice(st.lastText.length) : rawText;
                var replace = !isAppend;
                st.lastText = rawText;
                st.stableTicks = 0;
                if (delta) {
                  window.__auraSearchBridge.onDelta(delta, replace);
                }
              } else {
                st.stableTicks = (st.stableTicks || 0) + 1;
              }

              if (target && (hasNewTurn || turns.length === 0) && target.querySelectorAll) {
                // Source links / citations
                var srcMap = {};
                var srcList = [];
                target.querySelectorAll('a[href^="http"]').forEach(function(a) {
                  var href = a.href || '';
                  if (!href || /google\.[^/]+\/(search|sorry|accounts|preferences|url\?)/i.test(href)) return;
                  if (srcMap[href]) return;
                  srcMap[href] = 1;
                  var label = String(a.innerText || a.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                  if (!label) { try { label = new URL(href).hostname; } catch (_) { label = href; } }
                  srcList.push({ title: label.slice(0, 120), url: href });
                });
                if (srcList.length > 0) {
                  var sig = JSON.stringify(srcList.slice(0, 12));
                  if (sig !== st.sentSources) {
                    st.sentSources = sig;
                    window.__auraSearchBridge.onSources(srcList.slice(0, 12));
                  }
                }

                // Generated images (non-icon large imgs inside the reply turn)
                var imgs = [];
                var imgSeen = {};
                target.querySelectorAll('img[src]').forEach(function(img) {
                  var src = img.currentSrc || img.src || '';
                  if (!src || src.indexOf('data:image/gif') === 0) return;
                  if (/gstatic\.com\/favicon|google\.com\/images\/branding|googleusercontent\.com\/a\//i.test(src)) return;
                  var w = img.naturalWidth || img.width || 0;
                  var h = img.naturalHeight || img.height || 0;
                  if (w > 0 && w < 160 && h > 0 && h < 160) return;
                  if (imgSeen[src]) return;
                  imgSeen[src] = 1;
                  imgs.push({ url: src, alt: String(img.alt || '').slice(0, 120) });
                });
                if (imgs.length > 0) {
                  var isig = JSON.stringify(imgs.slice(0, 8));
                  if (isig !== st.sentImages) {
                    st.sentImages = isig;
                    window.__auraSearchBridge.onImages(imgs.slice(0, 8));
                  }
                }
              }

              var elapsed = Date.now() - (st.startedAt || Date.now());
              if (elapsed > 2500 && !isBusy && st.lastText && st.stableTicks >= 4) {
                st.armed = false;
                if (st.lastThought) window.__auraSearchBridge.onThought(st.lastThought, true);
                window.__auraSearchBridge.onDone();
              } else if (elapsed > 150000) {
                st.armed = false;
                if (!st.lastText) {
                  window.__auraSearchBridge.onError('Search response timed out.', false);
                }
                window.__auraSearchBridge.onDone();
              }
            }

            window.__auraSearchObserver = new MutationObserver(function() { extractResponse(); });
            window.__auraSearchObserver.observe(document.body || document.documentElement, { childList: true, subtree: true, characterData: true });
            window.__auraSearchTimer = setInterval(extractResponse, 650);
            return 'ok';
          } catch (e) {
            return 'err:' + String(e && e.message || e);
          }
        })();
    """.trimIndent()

    fun stopScript(): String = """
        (function() {
          try {
            var btn = document.querySelector('button[aria-label="Stop"]');
            if (btn) btn.click();
            if (window.__auraSearchState) window.__auraSearchState.armed = false;
            return JSON.stringify({ ok: Boolean(btn) });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    fun newThreadScript(): String = """
        (function() {
          try {
            var btn = document.querySelector('button[aria-label="New thread"], a[aria-label="New thread"]');
            if (!btn) return JSON.stringify({ ok: false, error: 'New thread button not found' });
            btn.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    fun openToolsMenuScript(): String = """
        (function() {
          try {
            ${captchaGuardJs()}
            var btn = document.querySelector('button[aria-label="Add files, tools, and select a model"], [role="button"][aria-label*="select a model"]');
            if (!btn) return JSON.stringify({ ok: false, error: 'Tools/model menu button not found' });
            btn.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    fun modelsScript(): String = """
        (function() {
          try {
            var found = [];
            var seen = {};
            var known = ['Hydrogen', 'Helium', 'Neon', 'Carbon'];
            var nodes = document.querySelectorAll('[role="menuitem"], [role="option"], [role="menuitemradio"], button');
            for (var i = 0; i < nodes.length; i++) {
              var txt = String(nodes[i].innerText || nodes[i].textContent || '').replace(/\s+/g, ' ').trim();
              if (!txt || txt.length > 100) continue;
              for (var k = 0; k < known.length; k++) {
                var nm = known[k];
                if (txt.indexOf(nm) >= 0 && !seen[nm.toLowerCase()]) {
                  seen[nm.toLowerCase()] = 1;
                  found.push({ id: nm.toLowerCase(), label: txt.slice(0, 48), subtitle: '' });
                }
              }
            }
            return JSON.stringify(found);
          } catch (_) {
            return '[]';
          }
        })();
    """.trimIndent()

    fun setModelScript(modelId: String): String = """
        (function() {
          try {
            var target = ${jsString(modelId.trim().lowercase())};
            var nodes = document.querySelectorAll('[role="menuitem"], [role="option"], [role="menuitemradio"], button');
            for (var i = 0; i < nodes.length; i++) {
              var txt = String(nodes[i].innerText || nodes[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
              if (txt && txt.indexOf(target) >= 0 && txt.length < 100) {
                nodes[i].click();
                return JSON.stringify({ ok: true });
              }
            }
            return JSON.stringify({ ok: false, error: 'Model not available on this account: ' + target });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    fun toggleToolScript(tool: SearchTool): String = """
        (function() {
          try {
            if (${jsString(tool.id)} === 'none') {
              var chips = document.querySelectorAll('[aria-label*="click to remove"]');
              var knownTools = ['create images', 'canvas', 'task agent'];
              var clicked = false;
              for (var c = 0; c < chips.length; c++) {
                var al = String(chips[c].getAttribute('aria-label') || '').toLowerCase();
                for (var k = 0; k < knownTools.length; k++) {
                  if (al.indexOf(knownTools[k]) >= 0) {
                    chips[c].click();
                    clicked = true;
                    break;
                  }
                }
              }
              return JSON.stringify({ ok: true, clicked: clicked });
            }
            var label = ${jsString(tool.menuText.lowercase())};
            var activeEls = document.querySelectorAll('[aria-label*="(active)"]');
            for (var a = 0; a < activeEls.length; a++) {
              var activeLabel = String(activeEls[a].getAttribute('aria-label') || '').toLowerCase();
              if (label && activeLabel.indexOf(label) >= 0) {
                return JSON.stringify({ ok: true });
              }
            }
            var nodes = document.querySelectorAll('[role="menuitem"], [role="option"], button, [role="button"]');
            for (var i = 0; i < nodes.length; i++) {
              var txt = String(nodes[i].innerText || nodes[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
              if (txt && txt.indexOf(label) >= 0 && txt.length < 80) {
                nodes[i].click();
                return JSON.stringify({ ok: true });
              }
            }
            return JSON.stringify({ ok: false, error: 'Tool option not found: ' + label });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    fun closeMenuScript(): String = """
        (function() {
          document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true }));
          return 'ok';
        })();
    """.trimIndent()

    fun parseModelsJson(raw: String): List<SearchModel> {
        val cleaned = unwrapEvalJson(raw)
        if (cleaned.isBlank() || cleaned == "[]") return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(cleaned) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val label = obj["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val subtitle = obj["subtitle"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (id.isEmpty() || label.isEmpty()) null else SearchModel(id, label, subtitle)
            }
        }.getOrDefault(emptyList())
    }

    fun parseSourcesJson(raw: String): List<SearchSource> {
        val cleaned = unwrapEvalJson(raw)
        if (cleaned.isBlank() || cleaned == "[]") return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(cleaned) as? JsonArray ?: return emptyList()
            parseSourcesArray(arr)
        }.getOrDefault(emptyList())
    }

    private fun parseSourcesArray(arr: JsonArray): List<SearchSource> =
        arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { url }
            if (url.isEmpty()) null else SearchSource(title, url)
        }

    private fun parseImagesArray(arr: JsonArray): List<SearchImage> =
        arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val alt = obj["alt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (url.isEmpty()) null else SearchImage(url, alt)
        }

    fun parseScriptResult(raw: String): SearchScriptResult {
        val cleaned = unwrapEvalJson(raw)
        if (cleaned.isBlank()) return SearchScriptResult(ok = false, error = "Empty script response")
        return runCatching {
            val obj = json.parseToJsonElement(cleaned) as? JsonObject
                ?: return SearchScriptResult(ok = false, error = cleaned.take(200))
            SearchScriptResult(
                ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: false,
                error = obj["error"]?.jsonPrimitive?.contentOrNull,
                busy = obj["busy"]?.jsonPrimitive?.booleanOrNull ?: false,
                pending = obj["pending"]?.jsonPrimitive?.booleanOrNull ?: false,
                captcha = obj["captcha"]?.jsonPrimitive?.booleanOrNull ?: false
            )
        }.getOrElse { SearchScriptResult(ok = false, error = cleaned.take(200)) }
    }

    fun parseSendBaseline(raw: String): Pair<Int, String> {
        val cleaned = unwrapEvalJson(raw)
        if (cleaned.isBlank()) return 0 to ""
        return runCatching {
            val obj = json.parseToJsonElement(cleaned) as? JsonObject ?: return 0 to ""
            val turns = obj["baselineTurns"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val prev = obj["prevLastText"]?.jsonPrimitive?.contentOrNull.orEmpty().take(1200)
            turns to prev
        }.getOrDefault(0 to "")
    }

    fun parseEventBatch(raw: String): List<SearchBridgeEvent> {
        val cleaned = unwrapEvalJson(raw)
        if (cleaned.isBlank() || cleaned == "[]") return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(cleaned) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "delta" -> {
                        val txt = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val replace = obj["replace"]?.jsonPrimitive?.booleanOrNull ?: false
                        if (txt.isEmpty()) null else SearchBridgeEvent.Delta(SearchDelta(txt, done = false, replace = replace))
                    }
                    "thought" -> {
                        val txt = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val done = obj["done"]?.jsonPrimitive?.booleanOrNull ?: false
                        if (txt.isEmpty()) null else SearchBridgeEvent.Thought(SearchThoughtUpdate(txt, done))
                    }
                    "sources" -> {
                        val items = (obj["items"] as? JsonArray)?.let(::parseSourcesArray).orEmpty()
                        if (items.isEmpty()) null else SearchBridgeEvent.Sources(items)
                    }
                    "images" -> {
                        val items = (obj["items"] as? JsonArray)?.let(::parseImagesArray).orEmpty()
                        if (items.isEmpty()) null else SearchBridgeEvent.Images(items)
                    }
                    "error" -> {
                        val msg = obj["message"]?.jsonPrimitive?.contentOrNull ?: "Search error"
                        val captcha = obj["captcha"]?.jsonPrimitive?.booleanOrNull ?: false
                        SearchBridgeEvent.Error(msg, captcha)
                    }
                    "done" -> SearchBridgeEvent.Done
                    else -> null
                }
            }
        }.getOrDefault(emptyList())
    }

    fun formatSourcesForToolCard(sources: List<SearchSource>): String =
        sources.joinToString("\n") { "[${it.title}](${it.url})" }

    private fun unwrapEvalJson(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return ""
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            runCatching {
                (json.parseToJsonElement(trimmed) as? JsonPrimitive)?.contentOrNull.orEmpty()
            }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    }
}
