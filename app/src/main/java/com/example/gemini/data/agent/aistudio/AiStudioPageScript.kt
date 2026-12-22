package com.example.gemini.data.agent.aistudio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

data class AiStudioModel(
    val id: String,
    val label: String
)

data class AiStudioDelta(
    val text: String,
    val done: Boolean,
    val error: String? = null,
    val thought: String? = null,
    val thoughtDone: Boolean = false
)

/** Latest left-pane thinking/work snapshot emitted by `AiStudioBridge`. */
data class AiStudioThoughtUpdate(
    val text: String,
    val done: Boolean = false
)

/** Result returned by a JS helper script that reports `{ok, error, busy, pending}`. */
data class AiStudioScriptResult(
    val ok: Boolean,
    val error: String? = null,
    val busy: Boolean = false,
    val pending: Boolean = false
)

/** Repository entry scraped from AI Studio's in-page "Import code from GitHub" dialog. */
data class AiStudioGitHubRepo(
    val name: String,
    val branch: String = "",
    val index: Int = 0
)

/** Version snapshot entry scraped from AI Studio's Versions panel. */
data class AiStudioVersionItem(
    val label: String,
    val subtitle: String = "",
    val index: Int = 0
)

/** Integration row scraped from AI Studio's Integrations panel. */
data class AiStudioIntegrationItem(
    val name: String,
    val description: String = "",
    val connected: Boolean = false,
    val index: Int = 0
)

/** Metadata snapshot returned by `zipExportMetaScript()` during ZIP download capture. */
data class AiStudioZipMeta(
    val status: String,
    val fileName: String = "ai-studio-project.zip",
    val size: Int = 0,
    val url: String = "",
    val error: String? = null
)

/**
 * Pure, self-contained JavaScript builders and tolerant JSON parsers for driving the
 * Google AI Studio Build page (`https://aistudio.google.com/app/apps`) inside a hidden WebView.
 */
object AiStudioPageScript {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Current models offered by the AI Studio Build chat model selector (Dec 2026).
     * Used as the offline fallback and until the live selector has been read from the page.
     */
    val staticModels: List<AiStudioModel> = listOf(
        AiStudioModel(id = "gemini-helium", label = "Gemini Helium (Default)"),
        AiStudioModel(id = "gemini-neon", label = "Gemini Neon (Paid)"),
        AiStudioModel(id = "gemini-hydrogen", label = "Gemini Hydrogen"),
        AiStudioModel(id = "gemini-carbon", label = "Gemini Carbon (Paid)"),
        AiStudioModel(id = "gemini-3.5-flash-lite", label = "Gemini 3.5 Flash Lite"),
        AiStudioModel(id = "gemini-flash-latest", label = "Gemini Flash Latest"),
        AiStudioModel(id = "gemini-flash-lite-latest", label = "Gemini Flash-Lite Latest")
    )

    private fun jsString(value: String): String {
        val sb = StringBuilder(value.length + 16)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /**
     * Installs `window.__auraBridge` with an in-page event queue so Kotlin can either
     * receive callbacks directly or drain them via `drainEventsScript()`.
     */
    fun bridgeInitScript(): String = """
        (function() {
          if (!Array.isArray(window.__auraAiStudioEvents)) {
            window.__auraAiStudioEvents = [];
          }
          if (!window.__auraBridge) {
            window.__auraBridge = {
              onDelta: function(chunk) {
                if (typeof chunk === 'string' && chunk.length > 0) {
                  window.__auraAiStudioEvents.push(JSON.stringify({ text: chunk, done: false }));
                } else if (chunk && typeof chunk === 'object') {
                  window.__auraAiStudioEvents.push(JSON.stringify(chunk));
                }
              },
              onThought: function(text, thoughtDone) {
                var clean = String(text || '').trim();
                if (!clean && !thoughtDone) return;
                window.__auraAiStudioEvents.push(JSON.stringify({
                  text: '',
                  thought: clean,
                  thoughtDone: !!thoughtDone,
                  done: false
                }));
              },
              onDone: function() {
                window.__auraAiStudioEvents.push(JSON.stringify({ text: '', done: true }));
              },
              onError: function(message) {
                var text = String(message || 'AI Studio turn failed').replace(/\s+/g, ' ').trim();
                if (!text) text = 'AI Studio turn failed';
                window.__auraAiStudioEvents.push(JSON.stringify({ text: '', done: true, error: text }));
              }
            };
          }
          return 'ok';
        })();
    """.trimIndent()

    /** Returns and clears buffered delta/done JSON events emitted by `captureScript()`. */
    fun drainEventsScript(): String = """
        (function() {
          var q = window.__auraAiStudioEvents;
          if (!Array.isArray(q) || q.length === 0) return '[]';
          window.__auraAiStudioEvents = [];
          return JSON.stringify(q);
        })();
    """.trimIndent()

    /** True when the capture observer/timer for the current document is still alive. */
    fun captureAliveScript(): String = """
        (function() {
          return !!(window.__auraAiStudioCaptureState && window.__auraAiStudioCaptureState.timer);
        })();
    """.trimIndent()

    /**
     * Stops capture for the current turn and clears the cross-navigation send marker in
     * `sessionStorage` so a later reload cannot mistake an old turn for a fresh reply.
     */
    fun disarmCaptureScript(): String = """
        (function() {
          try {
            if (typeof window.__auraAiStudioCaptureDisarm === 'function') {
              window.__auraAiStudioCaptureDisarm();
            }
          } catch (e) {}
          try { sessionStorage.removeItem('__auraAiStudioSendState'); } catch (e) {}
          return 'ok';
        })();
    """.trimIndent()

    /**
     * Step 1 of sending: finds the Build composer (a `contenteditable="plaintext-only"`
     * `div.prompt-textarea`, not a textarea), arms reply capture with the current reply count
     * as baseline, and types the message with `execCommand('insertText')` so Angular enables
     * its Send button. Call [submitScript] afterwards once Angular has re-rendered.
     */
    fun sendScript(text: String): String {
        val literal = jsString(text)
        return """
            (function() {
              try {
                var msg = $literal;
                var selectors = [
                  'ms-code-assistant-chat .prompt-textarea[contenteditable]',
                  'ms-autocomplete-textarea .prompt-textarea[contenteditable]',
                  '.prompt-textarea[role="textbox"][contenteditable]',
                  '.prompt-textarea[contenteditable]',
                  '.prompt-box-v2 [role="textbox"][contenteditable]',
                  '[role="textbox"][contenteditable="plaintext-only"]',
                  'ms-autocomplete-textarea textarea',
                  'textarea[aria-label*="prompt" i]',
                  'textarea[placeholder*="prompt" i]',
                  'textarea[placeholder*="build" i]',
                  'textarea[placeholder*="describe" i]',
                  '[contenteditable="true"][role="textbox"]',
                  '[role="textbox"][contenteditable="true"]',
                  '[contenteditable="true"]',
                  'textarea'
                ];
                function visible(el) {
                  if (!el) return false;
                  if (el.disabled) return false;
                  if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') return false;
                  return !!(el.offsetParent !== null || (el.getClientRects && el.getClientRects().length > 0));
                }
                var el = null;
                for (var i = 0; i < selectors.length; i++) {
                  var list = document.querySelectorAll(selectors[i]);
                  for (var j = 0; j < list.length; j++) {
                    if (visible(list[j])) { el = list[j]; break; }
                  }
                  if (el) break;
                }
                if (!el) return JSON.stringify({ ok: false, error: 'Composer not found on AI Studio page' });

                function findButtons() {
                  var scope = el.closest('ms-code-assistant-chat, form, .input-container, ms-orchestrator-composer-loader') || document;
                  var found = [];
                  var selectors2 = [
                    'button.send-button',
                    'button.build-button',
                    'button[aria-label="Send"]',
                    'button[aria-label*="send" i]',
                    'button[aria-label*="stop" i]',
                    'button[aria-label*="cancel" i]',
                    'button[type="submit"]'
                  ];
                  for (var k = 0; k < selectors2.length; k++) {
                    var btns = scope.querySelectorAll(selectors2[k]);
                    for (var m = 0; m < btns.length; m++) {
                      var b = btns[m];
                      if (visible(b) && found.indexOf(b) < 0) found.push(b);
                    }
                  }
                  if (found.length === 0) {
                    var all = document.querySelectorAll('button[aria-label]');
                    for (var n = 0; n < all.length; n++) {
                      var b2 = all[n];
                      var al = String(b2.getAttribute('aria-label') || '');
                      if (visible(b2) && /^(send|send message|stop|stop generating|cancel generating)${'$'}/i.test(al)) found.push(b2);
                    }
                  }
                  return found;
                }
                var btns = findButtons();
                for (var q = 0; q < btns.length; q++) {
                  var b3 = btns[q];
                  var lbl = String(b3.getAttribute('aria-label') || '');
                  var cls = String(b3.className || '');
                  if (/stop|cancel/i.test(lbl) || /(^|\s)running(\s|${'$'})/.test(cls)) {
                    return JSON.stringify({ ok: false, busy: true, error: 'AI Studio is still generating a reply. Wait for it to finish or tap Stop in AI Studio.' });
                  }
                }

                // Baseline: how many assistant replies already exist before this send.
                var replyCount = document.querySelectorAll('ms-console-assistant-response').length;
                if (replyCount === 0) {
                  replyCount = document.querySelectorAll(
                    '[data-turn-role="Model"], .model-prompt-container, ms-chat-turn[data-role="model"], .chat-turn-container.model, [class*="model-response"], [class*="assistant-message"]'
                  ).length;
                }
                if (typeof window.__auraAiStudioCaptureArm === 'function') {
                  try { window.__auraAiStudioCaptureArm(replyCount); } catch (e) {}
                } else {
                  try {
                    sessionStorage.setItem('__auraAiStudioSendState', JSON.stringify({ at: Date.now(), baseline: replyCount, href: location.href }));
                    window.__auraAiStudioEvents = [];
                  } catch (e) {}
                }

                el.focus();
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                  var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (setter && setter.set) setter.set.call(el, msg);
                  else el.value = msg;
                  el.dispatchEvent(new Event('input', { bubbles: true, cancelable: true }));
                  el.dispatchEvent(new Event('change', { bubbles: true, cancelable: true }));
                } else {
                  var selected = false;
                  try {
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(el);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    selected = true;
                  } catch (e) {}
                  var inserted = false;
                  try { inserted = document.execCommand('insertText', false, msg); } catch (e) { inserted = false; }
                  var afterText = String(el.innerText || el.textContent || '').replace(/\u00a0/g, ' ').trim();
                  var firstLine = msg.split('\n')[0].slice(0, 24).trim();
                  if (!inserted || afterText.length === 0 || (firstLine.length > 0 && afterText.indexOf(firstLine) < 0)) {
                    if (!selected) {
                      try { el.focus(); } catch (e) {}
                    }
                    el.textContent = msg;
                    try {
                      el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: false, inputType: 'insertText', data: msg }));
                    } catch (e) {
                      el.dispatchEvent(new Event('input', { bubbles: true, cancelable: true }));
                    }
                    el.dispatchEvent(new Event('change', { bubbles: true, cancelable: true }));
                  }
                }
                return JSON.stringify({ ok: true, typed: true });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /**
     * Step 2 of sending: waits for the real Send button to become enabled
     * (`button.send-button` on app chats, `button.build-button.is-ready` on the Build landing page)
     * and clicks it. Reports `pending:true` while Angular has not re-rendered yet.
     */
    fun submitScript(): String = """
        (function() {
          try {
            var maybeBusy = false;
            var candidates = document.querySelectorAll(
              'ms-code-assistant-chat button.send-button, button.send-button, button.build-button, button[aria-label="Send"], button[aria-label*="send" i], button[aria-label*="stop" i], button[aria-label*="cancel" i], button[type="submit"]'
            );
            var sendBtn = null;
            for (var i = 0; i < candidates.length; i++) {
              var b = candidates[i];
              if (!(b.offsetParent !== null || (b.getClientRects && b.getClientRects().length > 0))) continue;
              var label = String(b.getAttribute('aria-label') || '');
              var cls = String(b.className || '');
              if (/stop|cancel/i.test(label) || /(^|\s)running(\s|${'$'})/.test(cls)) { maybeBusy = true; continue; }
              if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
              if (/send/i.test(label) || /send-button|build-button/.test(cls)) {
                sendBtn = b;
                break;
              }
            }
            if (!sendBtn) {
              if (maybeBusy) {
                return JSON.stringify({ ok: false, busy: true, error: 'AI Studio is still generating a reply. Wait for it to finish or tap Stop in AI Studio.' });
              }
              return JSON.stringify({ ok: false, pending: true, error: 'Send button did not enable after typing on AI Studio page' });
            }
            var modal = null;
            var composers = document.querySelectorAll(
              'ms-code-assistant-chat .prompt-textarea, .prompt-textarea, [role="textbox"][contenteditable], textarea'
            );
            for (var c = 0; c < composers.length; c++) {
              if (composers[c].offsetParent !== null || (composers[c].getClientRects && composers[c].getClientRects().length > 0)) {
                modal = composers[c];
                break;
              }
            }
            if (!modal) return JSON.stringify({ ok: false, error: 'Composer not found on AI Studio page' });
            var txt = String(modal.innerText || modal.textContent || modal.value || '').trim();
            if (!txt) return JSON.stringify({ ok: false, pending: true, error: 'Composer is empty on AI Studio page' });
            sendBtn.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /**
     * Installs a `MutationObserver` + timer that streams the newest Build assistant reply
     * (`ms-console-assistant-response .bubble:not(.user)`) into `window.__auraBridge`.
     *
     * Capture only starts after [sendScript] arms a baseline reply count, which is also kept
     * in `sessionStorage` so navigating from `/app/apps` to the newly created `/app/apps/<id>`
     * page keeps the baseline. Existing chat history is never re-emitted.
     */
    fun captureScript(): String = """
        (function() {
          ${bridgeInitScript()}
          if (window.__auraAiStudioCaptureState && window.__auraAiStudioCaptureState.timer) {
            return 'ok';
          }
          var SEND_KEY = '__auraAiStudioSendState';
          function legacyReplyNodes() {
            return document.querySelectorAll(
              '[data-turn-role="Model"], .model-prompt-container, ms-chat-turn[data-role="model"], .chat-turn-container.model, [class*="model-response"], [class*="assistant-message"]'
            );
          }
          function isBuildPage() {
            return !!(document.querySelector('ms-code-assistant-chat, ms-console-assistant-response, .prompt-textarea, ms-orchestrator-composer-loader'));
          }
          function replyNodes() {
            var nodes = document.querySelectorAll('ms-console-assistant-response');
            if (nodes && nodes.length > 0) return nodes;
            if (isBuildPage()) return [];
            return legacyReplyNodes();
          }
          function cleanText(el) {
            if (!el) return '';
            var clone = el.cloneNode(true);
            if (clone.querySelectorAll) {
              var junk = clone.querySelectorAll('.material-symbols-outlined, button, .reference-id-button');
              for (var j = 0; j < junk.length; j++) {
                try { junk[j].parentNode.removeChild(junk[j]); } catch (e) {}
              }
            }
            return String(clone.innerText || clone.textContent || '').replace(/\s+/g, ' ').trim();
          }
          function readNodeText(node) {
            if (!node) return '';
            var tag = String(node.tagName || '').toLowerCase();
            var bubbles = node.querySelectorAll ? node.querySelectorAll('.bubble:not(.user)') : [];
            if (bubbles && bubbles.length > 0) {
              var parts = [];
              for (var i = 0; i < bubbles.length; i++) {
                var t = String(bubbles[i].innerText || bubbles[i].textContent || '').trim();
                if (t) parts.push(t);
              }
              if (parts.length > 0) return parts.join('\n\n');
            }
            if (tag === 'ms-console-assistant-response') return '';
            return String(node.innerText || node.textContent || '').trim();
          }
          function readNodeError(node) {
            if (!node || !node.querySelector) return '';
            var err = node.querySelector('ms-chat-turn-error, ms-error-callout, .error-title');
            if (!err) return '';
            var txt = cleanText(err);
            if (!txt) return '';
            return txt;
          }
          function sanitizeThoughtLine(raw) {
            return String(raw || '')
              .replace(/<!--/g, '< !--')
              .replace(/-->/g, '-- >')
              .replace(/\s+/g, ' ')
              .trim();
          }
          function readNodeThought(node) {
            if (!node || !node.querySelectorAll) return '';
            var finalReply = readNodeText(node).replace(/\s+/g, ' ').trim();
            var lines = [];
            var seen = {};
            function addLine(s) {
              var clean = sanitizeThoughtLine(s);
              if (!clean || clean.length < 2) return;
              if (clean.length > 360) clean = clean.slice(0, 357) + '...';
              if (finalReply && finalReply.length > 0 && (clean === finalReply || finalReply.indexOf(clean) === 0 && clean.length > 24)) return;
              if (seen[clean]) return;
              seen[clean] = true;
              lines.push(clean);
            }
            var thoughtSelectors = [
              'ms-thought-chunk',
              'ms-thought-process',
              '.thought-container',
              '.thoughts-container',
              '.thought-panel',
              '[class*="thought-content"]',
              '[class*="thought-header"]',
              '[class*="thinking-step"]',
              '[class*="tool-call"]',
              '[class*="step-row"]',
              '[class*="action-item"]',
              '[class*="file-change"]',
              '[class*="progress-step"]',
              'mat-expansion-panel .mat-expansion-panel-header-title',
              'mat-expansion-panel .mat-expansion-panel-body'
            ];
            for (var i = 0; i < thoughtSelectors.length && lines.length < 40; i++) {
              var els = node.querySelectorAll(thoughtSelectors[i]);
              for (var j = 0; j < els.length && lines.length < 40; j++) {
                var el = els[j];
                if (!el || (el.closest && el.closest('.bubble.user'))) continue;
                if (el.closest && el.closest('.bubble:not(.user)') && !/thought|step|tool|file-change|progress/i.test(thoughtSelectors[i])) continue;
                var txt = cleanText(el);
                if (!txt) continue;
                var splitLines = String(el.innerText || txt).split(/\n+/);
                if (splitLines.length > 1 && splitLines.length <= 12) {
                  for (var s = 0; s < splitLines.length && lines.length < 40; s++) {
                    addLine(splitLines[s]);
                  }
                } else {
                  addLine(txt);
                }
              }
            }
            // Fallback: turn headers/progress rows in the Build left pane outside old replies.
            var headers = document.querySelectorAll('.chat-output-pane .turn > .turn-header, .chat-output-pane .turn .step-title');
            for (var h = 0; h < headers.length && lines.length < 40; h++) {
              var hdr = headers[h];
              if (!hdr || (hdr.getAttribute && hdr.getAttribute('data-aura-aistudio-old'))) continue;
              var owner = hdr.closest ? hdr.closest('[data-aura-aistudio-old]') : null;
              if (owner) continue;
              var ht = cleanText(hdr);
              if (ht && /thinking|thought|running|creating|created|editing|edited|building|updating|updated|analyz|plan|files?|index\.html|styles|script|app\.tsx/i.test(ht)) {
                addLine(ht);
              }
            }
            var joined = lines.join('\n');
            if (joined.length > 6000) joined = joined.slice(0, 5997) + '...';
            return joined;
          }
          function isBuildChat() {
            return !!(document.querySelector('ms-code-assistant-chat') || document.querySelector('ms-console-assistant-response'));
          }
          function isGenerating() {
            if (isBuildChat()) {
              if (document.querySelector(
                'ms-code-assistant-chat button.send-button.running, ms-code-assistant-chat button.send-button[aria-label*="Stop" i], ms-code-assistant-chat button.send-button[aria-label*="Cancel" i], button.send-button[aria-label*="Stop" i]'
              )) return true;
              var headers = document.querySelectorAll('.chat-output-pane .turn > .turn-header');
              if (headers.length > 0) {
                var lastHeader = headers[headers.length - 1];
                var txt = String(lastHeader.innerText || lastHeader.textContent || '');
                if (/Running for|Thinking/i.test(txt)) return true;
              }
              return false;
            }
            return !!document.querySelector(
              'button[aria-label*="stop" i], button[aria-label*="cancel" i], [data-test-id="stop-button"], mat-progress-bar, [role="progressbar"]'
            );
          }

          var state = {
            lastText: '',
            lastThought: '',
            thoughtDoneSent: false,
            lastCount: 0,
            lastChangeAt: 0,
            sawOutput: false,
            doneSent: false,
            errorSent: false,
            lastError: '',
            armedAt: 0,
            baseline: 0,
            useMarker: false,
            observer: null,
            timer: null
          };
          window.__auraAiStudioCaptureState = state;

          try {
            var raw = sessionStorage.getItem(SEND_KEY);
            if (raw) {
              var saved = JSON.parse(raw);
              if (saved && typeof saved.at === 'number' && (Date.now() - saved.at) < 600000) {
                state.armedAt = saved.at;
                state.baseline = typeof saved.baseline === 'number' ? saved.baseline : 0;
                state.useMarker = false;
                state.lastChangeAt = state.armedAt;
              } else {
                sessionStorage.removeItem(SEND_KEY);
              }
            }
          } catch (e) {}
          if (!state.armedAt) state.baseline = replyNodes().length;

          function clearArmedStorage() {
            try { sessionStorage.removeItem(SEND_KEY); } catch (e) {}
          }
          function latestNode() {
            if (!state.armedAt) return null;
            var nodes = replyNodes();
            if (!nodes || nodes.length === 0) return null;
            if (state.useMarker) {
              var fresh = [];
              for (var i = 0; i < nodes.length; i++) {
                if (!nodes[i].getAttribute || !nodes[i].getAttribute('data-aura-aistudio-old')) fresh.push(nodes[i]);
              }
              if (fresh.length === 0) return null;
              return fresh[fresh.length - 1];
            }
            if (nodes.length <= state.baseline) return null;
            return nodes[nodes.length - 1];
          }
          function readLatestText() {
            var n = latestNode();
            return n ? readNodeText(n) : '';
          }
          function readLatestError() {
            var n = latestNode();
            return n ? readNodeError(n) : '';
          }
          function emit(text) {
            if (text && window.__auraBridge && typeof window.__auraBridge.onDelta === 'function') {
              window.__auraBridge.onDelta(text);
            }
          }
          function emitThought(text, thoughtDone) {
            if (window.__auraBridge && typeof window.__auraBridge.onThought === 'function') {
              window.__auraBridge.onThought(text, thoughtDone);
            }
          }
          function flush() {
            try {
              if (!state.armedAt) return;
              var nodes = replyNodes();
              state.lastCount = nodes ? nodes.length : 0;
              var errText = readLatestError();
              if (errText) {
                if (!state.errorSent || state.lastError !== errText) {
                  state.errorSent = true;
                  state.lastError = errText;
                  state.sawOutput = true;
                  state.lastChangeAt = Date.now();
                  if (state.lastThought && !state.thoughtDoneSent) {
                    state.thoughtDoneSent = true;
                    emitThought(state.lastThought, true);
                  }
                  state.doneSent = true;
                  clearArmedStorage();
                  if (window.__auraBridge && typeof window.__auraBridge.onError === 'function') {
                    window.__auraBridge.onError(errText);
                  }
                }
                return;
              }
              var current = readLatestText();
              var activeNode = latestNode();
              var thought = activeNode ? readNodeThought(activeNode) : '';
              var generating = isGenerating();
              if (thought && thought !== state.lastThought) {
                state.lastThought = thought;
                state.thoughtDoneSent = false;
                state.sawOutput = true;
                state.lastChangeAt = Date.now();
                emitThought(thought, !generating && current.length > 0);
              }
              if (current && current !== state.lastText) {
                if (state.lastText.length === 0) {
                  state.lastText = current;
                  state.sawOutput = true;
                  state.doneSent = false;
                  state.lastChangeAt = Date.now();
                  if (state.lastThought && !state.thoughtDoneSent) {
                    state.thoughtDoneSent = true;
                    emitThought(state.lastThought, true);
                  }
                  emit(current);
                } else if (current.length > state.lastText.length && current.indexOf(state.lastText) === 0) {
                  var delta = current.slice(state.lastText.length);
                  state.lastText = current;
                  state.sawOutput = true;
                  state.doneSent = false;
                  state.lastChangeAt = Date.now();
                  emit(delta);
                } else if (current.length >= state.lastText.length) {
                  var prefix = 0;
                  var max = Math.min(state.lastText.length, current.length);
                  while (prefix < max && state.lastText.charCodeAt(prefix) === current.charCodeAt(prefix)) prefix++;
                  var fresh = current.slice(prefix);
                  state.lastText = current;
                  if (fresh.length > 0) {
                    state.sawOutput = true;
                    state.doneSent = false;
                    state.lastChangeAt = Date.now();
                    emit(fresh);
                  }
                } else {
                  state.lastText = current;
                }
              }
              var settleMs = state.lastText.length > 0 ? 1500 : 4000;
              if (state.sawOutput && !state.doneSent && !generating && (Date.now() - state.lastChangeAt) > settleMs) {
                if (state.lastThought && !state.thoughtDoneSent) {
                  state.thoughtDoneSent = true;
                  emitThought(state.lastThought, true);
                }
                state.doneSent = true;
                clearArmedStorage();
                if (window.__auraBridge && typeof window.__auraBridge.onDone === 'function') {
                  window.__auraBridge.onDone();
                }
              }
            } catch (e) {}
          }

          window.__auraAiStudioCaptureArm = function(baseline) {
            var nodes = replyNodes();
            var count = nodes ? nodes.length : 0;
            for (var i = 0; i < count; i++) {
              try { nodes[i].setAttribute('data-aura-aistudio-old', '1'); } catch (e) {}
            }
            var oldHeaders = document.querySelectorAll('.chat-output-pane .turn > .turn-header, .chat-output-pane .turn .step-title');
            for (var j = 0; j < oldHeaders.length; j++) {
              try { oldHeaders[j].setAttribute('data-aura-aistudio-old', '1'); } catch (e) {}
            }
            state.baseline = typeof baseline === 'number' ? baseline : count;
            state.useMarker = true;
            state.armedAt = Date.now();
            state.lastChangeAt = state.armedAt;
            state.lastText = '';
            state.lastThought = '';
            state.thoughtDoneSent = false;
            state.lastCount = count;
            state.sawOutput = false;
            state.doneSent = false;
            state.errorSent = false;
            state.lastError = '';
            window.__auraAiStudioEvents = [];
            try {
              sessionStorage.setItem(SEND_KEY, JSON.stringify({ at: state.armedAt, baseline: state.baseline, href: location.href }));
            } catch (e) {}
          };
          window.__auraAiStudioCaptureReset = function() {
            window.__auraAiStudioCaptureArm(replyNodes().length);
          };
          window.__auraAiStudioCaptureDisarm = function() {
            state.armedAt = 0;
            state.useMarker = false;
            state.sawOutput = false;
            state.lastThought = '';
            state.thoughtDoneSent = false;
            state.doneSent = false;
            state.errorSent = false;
            state.lastError = '';
            state.baseline = replyNodes().length;
            clearArmedStorage();
          };
          window.__auraAiStudioCaptureTick = flush;

          if (state.observer) { try { state.observer.disconnect(); } catch (e) {} }
          if (state.timer) { try { clearInterval(state.timer); } catch (e) {} }
          var root = document.querySelector('main, [role="main"]') || document.body || document.documentElement;
          state.observer = new MutationObserver(flush);
          state.observer.observe(root, { childList: true, subtree: true, characterData: true });
          state.timer = setInterval(flush, 300);
          flush();
          return 'ok';
        })();
    """.trimIndent()

    /** Reads model-picker entries from an open AI Studio selector as JSON `[{"id":"...","label":"..."}]`. */
    fun modelsScript(): String = """
        (function() {
          try {
            var out = [];
            var seen = {};
            function slug(label) {
              var s = String(label || '').toLowerCase()
                .replace(/\((default|new|paid|free|beta|preview)\)/g, ' ')
                .replace(/\b(default|new|paid|free)\b/g, ' ')
                .replace(/[^a-z0-9.]+/g, '-')
                .replace(/-+/g, '-')
                .replace(/^-+|-+${'$'}/g, '');
              return s;
            }
            var items = document.querySelectorAll('mat-option, [role="option"], [data-model-id], [role="menuitemradio"]');
            for (var i = 0; i < items.length; i++) {
              var el = items[i];
              var labelEl = el.querySelector ? el.querySelector('.model-name-text') : null;
              var label = String((labelEl || el).innerText || (labelEl || el).textContent || '').replace(/\s+/g, ' ').trim();
              if (!label || label.length > 80) continue;
              var explicitId = el.getAttribute ? el.getAttribute('data-model-id') : null;
              if (!explicitId && !/gemini|learnlm|gemma/i.test(label)) continue;
              var id = explicitId || slug(label);
              if (!id || seen[id]) continue;
              seen[id] = true;
              out.push({ id: id, label: label });
            }
            return JSON.stringify(out);
          } catch (e) {
            return '[]';
          }
        })();
    """.trimIndent()

    /** Opens the AI Studio settings side panel that contains the chat model selector. */
    fun openModelPanelScript(): String = """
        (function() {
          try {
            var already = document.querySelector('.cdk-overlay-pane ms-settings-model-selector');
            if (already) return JSON.stringify({ ok: true, alreadyOpen: true });
            var candidates = [
              'ms-code-assistant-chat button.model-name',
              'button.page-settings-button',
              'button[aria-label="Settings"]',
              'button[aria-label*="model" i]'
            ];
            for (var i = 0; i < candidates.length; i++) {
              var els = document.querySelectorAll(candidates[i]);
              for (var j = 0; j < els.length; j++) {
                var el = els[j];
                if (el && !el.disabled && el.getAttribute('aria-disabled') !== 'true' &&
                    (el.offsetParent !== null || (el.getClientRects && el.getClientRects().length > 0))) {
                  el.click();
                  return JSON.stringify({ ok: true, clicked: candidates[i] });
                }
              }
            }
            return JSON.stringify({ ok: false, error: 'Model settings button not found' });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Returns panel/model-selector state: `{"panel":bool,"options":int}`. */
    fun modelPanelStateScript(): String = """
        (function() {
          try {
            var panel = document.querySelector('.cdk-overlay-pane ms-settings-model-selector');
            var options = document.querySelectorAll('mat-option').length;
            return JSON.stringify({ panel: !!panel, options: options });
          } catch (e) {
            return JSON.stringify({ panel: false, options: 0 });
          }
        })();
    """.trimIndent()

    /** Opens the Angular Material model select inside the open settings panel. */
    fun openModelSelectScript(): String = """
        (function() {
          try {
            var panel = null;
            var selector = document.querySelector('.cdk-overlay-pane ms-settings-model-selector');
            if (selector) {
              panel = selector.closest('.cdk-overlay-pane') || document.querySelector('.cdk-overlay-pane');
            }
            if (!panel) panel = document.querySelector('.cdk-overlay-pane');
            if (!panel) return JSON.stringify({ ok: false, error: 'Model settings panel is not open' });
            var trigger = panel.querySelector('ms-settings-model-selector .mat-mdc-select-trigger') ||
              panel.querySelector('ms-settings-model-selector [role="combobox"]');
            if (!trigger) return JSON.stringify({ ok: false, error: 'Model selector not found in settings panel' });
            if (trigger.getAttribute('aria-expanded') === 'true') return JSON.stringify({ ok: true, alreadyOpen: true });
            var r = trigger.getBoundingClientRect();
            var opts = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
            var types = ['pointerdown', 'mousedown', 'pointerup', 'mouseup'];
            for (var i = 0; i < types.length; i++) {
              trigger.dispatchEvent(new MouseEvent(types[i], opts));
            }
            trigger.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Clicks the model option matching an id or label (badges like New/Paid are ignored). */
    fun setModelScript(modelId: String): String {
        val target = jsString(modelId)
        return """
            (function() {
              try {
                var target = $target;
                function slug(label) {
                  var s = String(label || '').toLowerCase()
                    .replace(/\((default|new|paid|free|beta|preview)\)/g, ' ')
                    .replace(/\b(default|new|paid|free)\b/g, ' ')
                    .replace(/[^a-z0-9.]+/g, '-')
                    .replace(/-+/g, '-')
                    .replace(/^-+|-+${'$'}/g, '');
                  return s;
                }
                var targetSlug = slug(target);
                var targetLower = String(target || '').toLowerCase().replace(/\s+/g, ' ').trim();
                var items = document.querySelectorAll('mat-option, [role="option"], [data-model-id], [role="menuitemradio"], [role="option"] *');
                for (var i = 0; i < items.length; i++) {
                  var el = items[i];
                  if (!el || !el.getAttribute) continue;
                  var labelEl = el.querySelector ? el.querySelector('.model-name-text') : null;
                  var label = String((labelEl || el).innerText || (labelEl || el).textContent || '').replace(/\s+/g, ' ').trim();
                  if (!label || label.length > 80) continue;
                  var explicitId = String(el.getAttribute('data-model-id') || '').toLowerCase();
                  var id = explicitId || slug(label);
                  if (id === targetLower || id === targetSlug || slug(label) === targetSlug ||
                      label.toLowerCase() === targetLower || label.toLowerCase().indexOf(targetLower) === 0) {
                    el.click();
                    return JSON.stringify({ ok: true, id: target, label: label });
                  }
                }
                return JSON.stringify({ ok: false, error: 'Model option not found' });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Closes the model select and settings side panel without touching the composer. */
    fun closeModelPanelScript(): String = """
        (function() {
          try {
            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, keyCode: 27, which: 27 }));
            var btns = document.querySelectorAll('.cdk-overlay-pane button');
            for (var i = btns.length - 1; i >= 0; i--) {
              var b = btns[i];
              var lbl = String(b.getAttribute('aria-label') || '');
              var txt = String(b.innerText || '').trim();
              if (/close/i.test(lbl) || /^close${'$'}/i.test(txt)) {
                b.click();
                break;
              }
            }
            return 'ok';
          } catch (e) {
            return 'ok';
          }
        })();
    """.trimIndent()

    /** Opens the "Add attachment" menu on the AI Studio Build landing page. */
    fun openImportMenuScript(): String = """
        (function() {
          try {
            var existing = document.querySelector(
              '.cdk-overlay-pane button[data-import-id="github"], .cdk-overlay-pane button.add-menu-import-tile'
            );
            if (existing) return JSON.stringify({ ok: true, alreadyOpen: true });
            var btn = document.querySelector('button.add-menu-trigger, button[aria-label="Add attachment"]');
            if (!btn) return JSON.stringify({ ok: false, error: 'Add attachment button not found' });
            btn.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Clicks "Import from GitHub" inside the already-open attachment menu. */
    fun clickImportFromGitHubScript(): String = """
        (function() {
          try {
            var cand = document.querySelector('.cdk-overlay-pane button[data-import-id="github"]');
            if (!cand) {
              var btns = document.querySelectorAll('.cdk-overlay-pane button');
              for (var i = 0; i < btns.length; i++) {
                var txt = String(btns[i].innerText || btns[i].textContent || '').replace(/\s+/g, ' ').trim();
                if (txt.indexOf('Import from GitHub') >= 0) {
                  cand = btns[i];
                  break;
                }
              }
            }
            if (!cand) return JSON.stringify({ ok: false, error: 'Import from GitHub option not found' });
            cand.click();
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Best-effort JS helper to switch AI Studio's Build mode popover (`default` or `plan`). */
    fun setModeScript(modeId: String): String {
        val target = jsString(modeId.lowercase())
        return """
            (function() {
              try {
                var target = $target;
                if (target === 'max') {
                  return JSON.stringify({ ok: false, error: 'Max mode is locked in AI Studio' });
                }
                function visible(el) {
                  return !!(el && (el.offsetParent !== null || (el.getClientRects && el.getClientRects().length > 0)));
                }
                function clean(el) {
                  return String((el && (el.innerText || el.textContent)) || '').replace(/\s+/g, ' ').trim();
                }
                function findOption() {
                  var nodes = document.querySelectorAll('.cdk-overlay-pane button, .cdk-overlay-pane [role="radio"], .cdk-overlay-pane [role="option"], .cdk-overlay-pane [role="tab"], .cdk-overlay-pane label');
                  for (var i = 0; i < nodes.length; i++) {
                    var n = nodes[i];
                    if (!visible(n)) continue;
                    if (n.disabled || (n.getAttribute && n.getAttribute('aria-disabled') === 'true')) continue;
                    var t = clean(n).toLowerCase();
                    if (t === target || t.indexOf(target + ' mode') === 0 || t.indexOf(target + ' ') === 0) {
                      return n;
                    }
                  }
                  return null;
                }
                var opt = findOption();
                if (!opt) {
                  var explicitTrigger = document.querySelector('button.mode-selector-button');
                  var triggerBtn = explicitTrigger && visible(explicitTrigger) && !explicitTrigger.disabled ? explicitTrigger : null;
                  if (!triggerBtn) {
                    var triggers = document.querySelectorAll('ms-code-assistant-chat button, .prompt-box-v2 button, button');
                    for (var k = 0; k < triggers.length; k++) {
                      var btn = triggers[k];
                      if (!visible(btn) || btn.disabled) continue;
                      var lbl = (clean(btn) + ' ' + String(btn.getAttribute('aria-label') || '')).toLowerCase();
                      if (/gemini|learnlm|model|send|build|attach|settings/.test(lbl)) continue;
                      if (/^\s*(default|plan|max)\b/.test(clean(btn).toLowerCase())) {
                        triggerBtn = btn;
                        break;
                      }
                    }
                  }
                  if (!triggerBtn) return JSON.stringify({ ok: false, error: 'Mode control not found on page' });
                  var curLabel = clean(triggerBtn).toLowerCase();
                  if (curLabel.indexOf(target) === 0 && !document.querySelector('.cdk-overlay-pane button.mode-stop')) {
                    return JSON.stringify({ ok: true, mode: target, alreadySelected: true });
                  }
                  if (!document.querySelector('.cdk-overlay-pane button.mode-stop')) {
                    triggerBtn.click();
                  }
                  opt = findOption();
                }
                if (!opt) return JSON.stringify({ ok: false, pending: true, error: 'Mode option not visible yet' });
                opt.click();
                try {
                  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, keyCode: 27, which: 27 }));
                } catch (e) {}
                return JSON.stringify({ ok: true, mode: target });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Reads plan/account indicator text from the page as JSON, ignoring empty placeholders like `Google Account: ()`. */
    fun readPlanScript(): String = """
        (function() {
          try {
            function sanitize(s) {
              var out = String(s || '')
                .replace(/\(\s*\)/g, '')
                .replace(/\[\s*\]/g, '')
                .replace(/\s+/g, ' ')
                .replace(/[:\-–—]+\s*${'$'}/, '')
                .trim();
              if (!out) return '';
              if (/^(google\s*account|account|sign\s*in|login|menu|open|close|settings|profile)$/i.test(out)) return '';
              return out;
            }
            var parts = [];
            var seen = {};
            function addPart(v) {
              var clean = sanitize(v);
              if (!clean || seen[clean.toLowerCase()]) return;
              seen[clean.toLowerCase()] = true;
              parts.push(clean);
            }
            // Prefer exact AI Studio header spans so mobile WebView still captures email + Pro Trial badge.
            var acctSpan = document.querySelector('.account-switcher-text');
            var badgeSpan = document.querySelector('.navbar-badge, .tier-badge, [class*="plan-badge"]');
            if (acctSpan) addPart(acctSpan.textContent || acctSpan.innerText || '');
            if (badgeSpan) addPart(badgeSpan.textContent || badgeSpan.innerText || '');
            if (parts.length > 0) {
              return JSON.stringify({ plan: parts.join(' · ') });
            }
            var candidates = document.querySelectorAll(
              '.account-switcher-button, [aria-label*="plan" i], [aria-label*="tier" i], [aria-label*="billing" i], [aria-label*="Google Account" i], .tier-badge, [class*="plan-badge"]'
            );
            for (var i = 0; i < candidates.length && parts.length < 3; i++) {
              var el = candidates[i];
              var text = sanitize(el.innerText || el.textContent || '');
              var aria = sanitize(el.getAttribute('aria-label') || '');
              var txt = '';
              if (text && /pro|ultra|trial|free|paid|plan|tier|@/i.test(text) && text.length <= 100) txt = text;
              else if (aria && aria.length <= 100) txt = aria;
              else if (text && text.length <= 100) txt = text;
              addPart(txt);
            }
            return JSON.stringify({ plan: parts.join(' · ') });
          } catch (e) {
            return JSON.stringify({ plan: '' });
          }
        })();
    """.trimIndent()

    /** Tolerant parser: converts `[{"id":"...","label":"..."}]` into models; blank/invalid -> empty list. */
    fun parseModelsJson(raw: String): List<AiStudioModel> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(trimmed) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val label = (obj["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (id.isEmpty() && label.isEmpty()) return@mapNotNull null
                AiStudioModel(
                    id = id.ifEmpty { label.lowercase().replace(Regex("[^a-z0-9.\\-_]+"), "-").trim('-') },
                    label = label.ifEmpty { id }
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Tolerant parser for delta payloads `{"text":"...","done":false,"thought":"...","thoughtDone":false}` or null on invalid input. */
    fun mapDeltaPayload(raw: String): AiStudioDelta? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val done = obj["done"]?.jsonPrimitive?.booleanOrNull ?: false
            val error = obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val thoughtEl = obj["thought"] as? JsonPrimitive
            val thought = thoughtEl?.contentOrNull?.trim()
            val thoughtDone = obj["thoughtDone"]?.jsonPrimitive?.booleanOrNull ?: false
            AiStudioDelta(
                text = text,
                done = done,
                error = error,
                thought = thought,
                thoughtDone = thoughtDone
            )
        }.getOrNull()
    }

    /** Extracts a JSON array of event strings produced by `drainEventsScript()`. */
    fun parseEventBatch(raw: String): List<AiStudioDelta> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(trimmed) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val payload = (el as? JsonPrimitive)?.contentOrNull ?: el.toString()
                mapDeltaPayload(payload)
            }
        }.getOrDefault(emptyList())
    }

    /** Parses `{ok, error, busy, pending}` script results. Blank/invalid payloads are failures. */
    fun parseScriptResult(raw: String): AiStudioScriptResult {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty() || trimmed == "null") {
            return AiStudioScriptResult(ok = false, error = "Empty response from AI Studio page")
        }
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject
                ?: return AiStudioScriptResult(ok = false, error = "Unexpected response from AI Studio page")
            AiStudioScriptResult(
                ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: true,
                error = obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                busy = obj["busy"]?.jsonPrimitive?.booleanOrNull ?: false,
                pending = obj["pending"]?.jsonPrimitive?.booleanOrNull ?: false
            )
        }.getOrElse { AiStudioScriptResult(ok = false, error = it.message ?: "Invalid response from AI Studio page") }
    }

    /** Removes empty placeholders like `Google Account: ()` from plan/account labels. */
    fun sanitizePlan(raw: String?): String? {
        val source = raw?.trim().orEmpty()
        if (source.isEmpty()) return null
        val placeholderRegex = Regex(
            "^(?:google\\s*account|account|sign\\s*in|login|menu|open|close|settings|profile)$",
            RegexOption.IGNORE_CASE
        )
        val cleaned = source.split('·')
            .map { part ->
                part.replace(Regex("\\(\\s*\\)"), "")
                    .replace(Regex("\\[\\s*]"), "")
                    .replace(Regex("\\s+"), " ")
                    .replace(Regex("[:\\-–—]+\\s*$"), "")
                    .trim()
            }
            .filter { it.isNotEmpty() && !placeholderRegex.matches(it) }
            .distinct()
            .joinToString(" · ")
        return cleaned.takeIf { it.isNotEmpty() }
    }

    /** Extracts plan string from `readPlanScript()` JSON result. */
    fun parsePlanJson(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            sanitizePlan(obj["plan"]?.jsonPrimitive?.contentOrNull)
        }.getOrNull()
    }

    // ------------------------------------------------------------------ Phase 3: Zero Browser Leak (In-App Sheets & File Upload)

    /** Injects a file into the composer's `<input type="file">` using DataTransfer + base64 decoding. */
    fun attachFileScript(fileName: String, mimeType: String, base64Data: String): String {
        val nameLit = jsString(fileName)
        val mimeLit = jsString(mimeType.ifBlank { "application/octet-stream" })
        val dataLit = jsString(base64Data)
        return """
            (function() {
              try {
                var fileName = $nameLit;
                var mimeType = $mimeLit;
                var b64 = $dataLit;
                var inputs = document.querySelectorAll(
                  'ms-code-assistant-chat input[type="file"], ms-orchestrator-composer-loader input[type="file"], form input[type="file"], input[type="file"]'
                );
                if (!inputs || inputs.length === 0) {
                  return JSON.stringify({ ok: false, error: 'File input not found on AI Studio page' });
                }
                function matchesAccept(inp, mime, name) {
                  var acc = String((inp.getAttribute && inp.getAttribute('accept')) || '').trim().toLowerCase();
                  if (!acc) return true;
                  var tokens = acc.split(',');
                  var m = String(mime || '').toLowerCase();
                  var ext = name.indexOf('.') >= 0 ? name.slice(name.lastIndexOf('.')).toLowerCase() : '';
                  for (var t = 0; t < tokens.length; t++) {
                    var tok = tokens[t].trim();
                    if (!tok) continue;
                    if (tok === '*/*' || tok === m) return true;
                    if (tok.slice(-2) === '/*' && m.indexOf(tok.slice(0, -1)) === 0) return true;
                    if (tok[0] === '.' && ext && tok === ext) return true;
                  }
                  return false;
                }
                var input = inputs[0];
                for (var k = 0; k < inputs.length; k++) {
                  if (matchesAccept(inputs[k], mimeType, fileName)) {
                    input = inputs[k];
                    break;
                  }
                }
                var bin = atob(b64);
                var len = bin.length;
                var bytes = new Uint8Array(len);
                for (var i = 0; i < len; i++) bytes[i] = bin.charCodeAt(i);
                var file = new File([bytes], fileName, { type: mimeType });
                var dt = new DataTransfer();
                if (input.files && input.multiple) {
                  for (var j = 0; j < input.files.length; j++) dt.items.add(input.files[j]);
                }
                dt.items.add(file);
                var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'files');
                if (setter && setter.set) setter.set.call(input, dt.files);
                else input.files = dt.files;
                input.dispatchEvent(new Event('input', { bubbles: true, cancelable: true }));
                input.dispatchEvent(new Event('change', { bubbles: true, cancelable: true }));
                return JSON.stringify({ ok: true, count: dt.files.length, name: fileName });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Closes any open Angular CDK dialog overlay on the AI Studio page. */
    fun closeOverlayDialogScript(): String = """
        (function() {
          try {
            var closeBtns = document.querySelectorAll('.cdk-overlay-pane button[aria-label*="close" i], .cdk-overlay-pane button.close-button');
            for (var i = closeBtns.length - 1; i >= 0; i--) {
              try { closeBtns[i].click(); } catch (e) {}
            }
            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, keyCode: 27, which: 27 }));
            return 'ok';
          } catch (e) {
            return 'ok';
          }
        })();
    """.trimIndent()

    /** Reads visible repositories (and auth state) from AI Studio's open "Import code from GitHub" dialog. */
    fun readGitHubReposScript(query: String = ""): String {
        val qLit = jsString(query.trim())
        return """
            (function() {
              try {
                var q = $qLit;
                var pane = document.querySelector('.cdk-overlay-pane.github-import-dialog-panel') ||
                  document.querySelector('.cdk-overlay-pane.mat-mdc-dialog-panel') ||
                  document.querySelector('.cdk-overlay-pane');
                if (!pane) return JSON.stringify({ ok: false, pending: true, error: 'GitHub import dialog not open' });
                var paneText = String(pane.innerText || pane.textContent || '').replace(/\s+/g, ' ');
                var needsAuth = /connect\s+(?:your\s+)?github|authorize\s+github|sign\s+in\s+(?:with|to)\s+github/i.test(paneText) &&
                  !/choose\s+a\s+repository/i.test(paneText);
                if (q) {
                  var searchInput = pane.querySelector('input[placeholder*="search" i], input[aria-label*="search" i], input[type="search"], input[type="text"]');
                  if (searchInput) {
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                    if (setter && setter.set) setter.set.call(searchInput, q);
                    else searchInput.value = q;
                    searchInput.dispatchEvent(new Event('input', { bubbles: true }));
                    searchInput.dispatchEvent(new Event('change', { bubbles: true }));
                  }
                }
                var repos = [];
                var seen = {};
                var buttons = pane.querySelectorAll('button');
                for (var i = 0; i < buttons.length; i++) {
                  var btn = buttons[i];
                  var bl = String(btn.innerText || btn.textContent || '').replace(/\s+/g, ' ').trim();
                  if (!/^import${'$'}/i.test(bl)) continue;
                  var row = btn.closest('.repo-item, li, [role="listitem"], .repo-row, .repository-item, .import-repo-row') ||
                    (btn.parentElement && btn.parentElement.parentElement) ||
                    btn.parentElement;
                  var nameEl = row && row.querySelector ? row.querySelector('.repo-name') : null;
                  var branchEl = row && row.querySelector ? row.querySelector('.branch') : null;
                  var repoName = nameEl ? String(nameEl.innerText || nameEl.textContent || '').replace(/\s+/g, ' ').trim() : '';
                  var branch = branchEl ? String(branchEl.innerText || branchEl.textContent || '').replace(/\s+/g, ' ').trim() : '';
                  if (!repoName) {
                    var rowText = String((row && (row.innerText || row.textContent)) || '').replace(/\s+/g, ' ').trim();
                    rowText = rowText.replace(/\bimport${'$'}/i, '').trim();
                    if (!rowText) continue;
                    var parts = rowText.split(/\s*[·•]\s*/);
                    repoName = String(parts[0] || rowText).trim();
                    if (!branch && parts.length > 1) branch = String(parts[1] || '').trim();
                  }
                  if (!repoName || seen[repoName + '|' + branch]) continue;
                  seen[repoName + '|' + branch] = true;
                  repos.push({ name: repoName, branch: branch, index: repos.length });
                }
                return JSON.stringify({ ok: true, needsAuth: needsAuth, repos: repos });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Clicks the `Import` button matching [repoName] / [index] inside the open GitHub import dialog. */
    fun clickGitHubRepoImportScript(repoName: String, index: Int): String {
        val nameLit = jsString(repoName.trim())
        return """
            (function() {
              try {
                var targetName = $nameLit.toLowerCase();
                var targetIndex = $index;
                var pane = document.querySelector('.cdk-overlay-pane.github-import-dialog-panel') ||
                  document.querySelector('.cdk-overlay-pane.mat-mdc-dialog-panel') ||
                  document.querySelector('.cdk-overlay-pane');
                if (!pane) return JSON.stringify({ ok: false, error: 'GitHub import dialog closed' });
                var buttons = pane.querySelectorAll('button');
                var importBtns = [];
                for (var i = 0; i < buttons.length; i++) {
                  var btn = buttons[i];
                  var bl = String(btn.innerText || btn.textContent || '').replace(/\s+/g, ' ').trim();
                  if (!/^import${'$'}/i.test(bl)) continue;
                  var row = btn.closest('.repo-item, li, [role="listitem"], .repo-row, .repository-item, .import-repo-row') ||
                    (btn.parentElement && btn.parentElement.parentElement) ||
                    btn.parentElement;
                  var nameEl = row && row.querySelector ? row.querySelector('.repo-name') : null;
                  var rowText = String((nameEl && (nameEl.innerText || nameEl.textContent)) || (row && (row.innerText || row.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  if (targetName && rowText.indexOf(targetName) >= 0) {
                    btn.click();
                    return JSON.stringify({ ok: true, name: targetName });
                  }
                  importBtns.push(btn);
                }
                if (targetIndex >= 0 && targetIndex < importBtns.length) {
                  importBtns[targetIndex].click();
                  return JSON.stringify({ ok: true, index: targetIndex });
                }
                return JSON.stringify({ ok: false, error: 'Repository import button not found' });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Clicks an AI Studio Build header/panel tab (`Versions`, `Instructions`, `Integrations`, `Code`, `Preview`, `GitHub`). */
    fun openProjectTabScript(tabName: String): String {
        val tabLit = jsString(tabName.trim().lowercase())
        return """
            (function() {
              try {
                var target = $tabLit;
                function visible(el) {
                  return !!(el && (el.offsetParent !== null || (el.getClientRects && el.getClientRects().length > 0)));
                }
                var els = document.querySelectorAll('button, [role="tab"], a[role="tab"], [role="menuitem"]');
                // Pass 1: exact label or aria-label match so "code" never hits "Import code from GitHub".
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  if (!visible(el) || el.disabled) continue;
                  var txt = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  var aria = String(el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  if (txt === target || aria === target) {
                    el.click();
                    return JSON.stringify({ ok: true, tab: target });
                  }
                }
                // Pass 2: prefix/contains match, skipping import/copy/download buttons when selecting "code".
                for (var j = 0; j < els.length; j++) {
                  var el2 = els[j];
                  if (!visible(el2) || el2.disabled) continue;
                  var txt2 = String(el2.innerText || el2.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  var aria2 = String(el2.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  var combined = txt2 + ' ' + aria2;
                  if (target === 'code' && /\b(import|copy|download|export|github)\b/.test(combined)) continue;
                  if (txt2.indexOf(target) === 0 || aria2.indexOf(target) >= 0) {
                    el2.click();
                    return JSON.stringify({ ok: true, tab: target });
                  }
                }
                return JSON.stringify({ ok: false, error: 'Tab not found: ' + target });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Scrapes version history entries from the currently open Versions panel. */
    fun readVersionsScript(): String = """
        (function() {
          try {
            var root = document.querySelector('.cdk-overlay-pane, [class*="version-history"], [class*="versions-panel"], main') || document;
            var nodes = root.querySelectorAll('[class*="version-item"], [class*="history-item"], [role="listitem"], li');
            var items = [];
            var seen = {};
            for (var i = 0; i < nodes.length && items.length < 40; i++) {
              var n = nodes[i];
              var text = String(n.innerText || n.textContent || '').replace(/\s+/g, ' ').trim();
              if (!text || text.length < 2 || text.length > 160) continue;
              if (!/version|v\d|ago|today|yesterday|am|pm|restor|checkpoint|snapshot|:\d\d/i.test(text)) continue;
              if (seen[text]) continue;
              seen[text] = true;
              var parts = text.split(/\s*[·•\n]\s*/);
              items.push({
                label: String(parts[0] || text).trim().slice(0, 80),
                subtitle: parts.length > 1 ? parts.slice(1).join(' · ').trim().slice(0, 100) : '',
                index: items.length
              });
            }
            return JSON.stringify({ ok: true, items: items });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e), items: [] });
          }
        })();
    """.trimIndent()

    /** Triggers restore on version row [index] inside the open Versions panel. */
    fun restoreVersionScript(index: Int): String = """
        (function() {
          try {
            var targetIdx = $index;
            var root = document.querySelector('.cdk-overlay-pane, [class*="version-history"], [class*="versions-panel"], main') || document;
            var nodes = root.querySelectorAll('[class*="version-item"], [class*="history-item"], [role="listitem"], li');
            var matches = [];
            for (var i = 0; i < nodes.length; i++) {
              var n = nodes[i];
              var text = String(n.innerText || n.textContent || '').replace(/\s+/g, ' ').trim();
              if (!text || text.length < 2 || text.length > 160) continue;
              if (!/version|v\d|ago|today|yesterday|am|pm|restor|checkpoint|snapshot|:\d\d/i.test(text)) continue;
              matches.push(n);
            }
            var row = matches[targetIdx];
            if (!row) return JSON.stringify({ ok: false, error: 'Version entry not found' });
            var btn = row.querySelector('button[aria-label*="restore" i], button');
            if (btn) btn.click();
            else row.click();
            return JSON.stringify({ ok: true, index: targetIdx });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Reads custom system/project instructions text from the open Instructions panel. */
    fun readInstructionsScript(): String = """
        (function() {
          try {
            var selectors = [
              'textarea[aria-label*="instruction" i]',
              'textarea[placeholder*="instruction" i]',
              '[class*="instruction"] textarea',
              '.cdk-overlay-pane textarea',
              '[contenteditable="true"][aria-label*="instruction" i]'
            ];
            for (var i = 0; i < selectors.length; i++) {
              var el = document.querySelector(selectors[i]);
              if (!el) continue;
              var val = el.tagName === 'TEXTAREA' || el.tagName === 'INPUT'
                ? String(el.value || '')
                : String(el.innerText || el.textContent || '');
              return JSON.stringify({ ok: true, text: val });
            }
            return JSON.stringify({ ok: false, error: 'Instructions input not found on page', text: '' });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e), text: '' });
          }
        })();
    """.trimIndent()

    /** Writes custom system/project instructions and triggers Save/Apply when available. */
    fun saveInstructionsScript(text: String): String {
        val textLit = jsString(text)
        return """
            (function() {
              try {
                var val = $textLit;
                var selectors = [
                  'textarea[aria-label*="instruction" i]',
                  'textarea[placeholder*="instruction" i]',
                  '[class*="instruction"] textarea',
                  '.cdk-overlay-pane textarea',
                  '[contenteditable="true"][aria-label*="instruction" i]'
                ];
                var el = null;
                for (var i = 0; i < selectors.length; i++) {
                  el = document.querySelector(selectors[i]);
                  if (el) break;
                }
                if (!el) return JSON.stringify({ ok: false, error: 'Instructions input not found on page' });
                el.focus();
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                  var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (setter && setter.set) setter.set.call(el, val);
                  else el.value = val;
                } else {
                  el.textContent = val;
                }
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                var saveBtns = document.querySelectorAll('.cdk-overlay-pane button, button[aria-label*="save" i]');
                for (var j = 0; j < saveBtns.length; j++) {
                  var b = saveBtns[j];
                  var bl = String(b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim();
                  if (/^(save|apply|done|update)${'$'}/i.test(bl) && !b.disabled) {
                    b.click();
                    break;
                  }
                }
                return JSON.stringify({ ok: true });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Scrapes integration rows (Google Drive, Google Sheets, etc.) from the open Integrations panel. */
    fun readIntegrationsScript(): String = """
        (function() {
          try {
            var root = document.querySelector('.cdk-overlay-pane, [class*="integrations"], main') || document;
            var cards = root.querySelectorAll('[class*="integration-card"], [class*="integration-item"], [class*="integration-row"], [role="listitem"]');
            var items = [];
            var seen = {};
            for (var i = 0; i < cards.length && items.length < 30; i++) {
              var c = cards[i];
              var text = String(c.innerText || c.textContent || '').replace(/\s+/g, ' ').trim();
              if (!text || text.length < 3 || text.length > 220) continue;
              if (!/google\s*drive|google\s*sheets|gmail|calendar|docs|github|firebase|supabase|connect|integrat/i.test(text)) continue;
              var titleEl = c.querySelector('h3, h4, .title, [class*="name"]');
              var name = String((titleEl && titleEl.innerText) || text.split(/\n/)[0] || text).replace(/\s+/g, ' ').trim().slice(0, 60);
              if (!name || seen[name]) continue;
              seen[name] = true;
              var connected = /\bconnected\b|\benabled\b|\bdisconnect\b/i.test(text) || !!c.querySelector('input[type="checkbox"]:checked, [aria-checked="true"]');
              var desc = text.replace(name, '').replace(/\b(connect|disconnect|connected|enable|disable|manage)\b/gi, '').replace(/\s+/g, ' ').trim().slice(0, 120);
              items.push({ name: name, description: desc, connected: connected, index: items.length });
            }
            return JSON.stringify({ ok: true, items: items });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e), items: [] });
          }
        })();
    """.trimIndent()

    /** Clicks Connect / Disconnect / toggle on integration row [index] inside the open Integrations panel. */
    fun toggleIntegrationScript(index: Int): String = """
        (function() {
          try {
            var targetIdx = $index;
            var root = document.querySelector('.cdk-overlay-pane, [class*="integrations"], main') || document;
            var cards = root.querySelectorAll('[class*="integration-card"], [class*="integration-item"], [class*="integration-row"], [role="listitem"]');
            var matches = [];
            for (var i = 0; i < cards.length; i++) {
              var c = cards[i];
              var text = String(c.innerText || c.textContent || '').replace(/\s+/g, ' ').trim();
              if (!text || text.length < 3 || text.length > 220) continue;
              if (!/google\s*drive|google\s*sheets|gmail|calendar|docs|github|firebase|supabase|connect|integrat/i.test(text)) continue;
              matches.push(c);
            }
            var card = matches[targetIdx];
            if (!card) return JSON.stringify({ ok: false, error: 'Integration row not found' });
            var btn = card.querySelector('button, [role="switch"], input[type="checkbox"]');
            if (!btn) return JSON.stringify({ ok: false, error: 'Integration toggle not found' });
            btn.click();
            return JSON.stringify({ ok: true, index: targetIdx });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    // ------------------------------------------------------------------ Phase 4: ZIP Export Capture (supports blob: downloads)

    /** Arms a temporary blob/anchor hook so AI Studio's client-side `Download ZIP` bytes are captured inside WebView. */
    fun armZipExportScript(): String = """
        (function() {
          try {
            window.__auraZipExport = { status: 'idle', fileName: 'ai-studio-project.zip', size: 0, base64: '', url: '', error: '' };
            if (!window.__auraZipHooked) {
              window.__auraZipHooked = true;
              window.__auraBlobMap = {};
              var origCreate = URL.createObjectURL.bind(URL);
              URL.createObjectURL = function(obj) {
                var blobUrl = origCreate(obj);
                try {
                  if (obj && typeof obj.size === 'number' && obj.size > 0 && window.__auraZipExport) {
                    window.__auraBlobMap[blobUrl] = obj;
                  }
                } catch (e) {}
                return blobUrl;
              };
              var origClick = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function() {
                try {
                  var href = String(this.getAttribute('href') || this.href || '');
                  var dl = this.getAttribute('download') || '';
                  if (window.__auraZipExport && window.__auraZipExport.armed && (dl || /\.zip(\?|${'$'})/i.test(href))) {
                    var fname = dl || 'ai-studio-project.zip';
                    window.__auraZipExport.fileName = fname;
                    var blob = window.__auraBlobMap ? window.__auraBlobMap[href] : null;
                    if (blob) {
                      if (blob.size > 25 * 1024 * 1024) {
                        window.__auraZipExport.status = 'error';
                        window.__auraZipExport.error = 'ZIP archive exceeds 25 MB inline export limit';
                        return;
                      }
                      window.__auraZipExport.status = 'reading';
                      window.__auraZipExport.size = blob.size;
                      var reader = new FileReader();
                      reader.onloadend = function() {
                        try {
                          var res = String(reader.result || '');
                          var comma = res.indexOf(',');
                          window.__auraZipExport.base64 = comma >= 0 ? res.slice(comma + 1) : res;
                          window.__auraZipExport.status = 'ready';
                        } catch (err) {
                          window.__auraZipExport.status = 'error';
                          window.__auraZipExport.error = String(err && err.message || err);
                        }
                      };
                      reader.onerror = function() {
                        window.__auraZipExport.status = 'error';
                        window.__auraZipExport.error = 'Failed to read ZIP blob';
                      };
                      reader.readAsDataURL(blob);
                      return;
                    } else if (/^https?:/i.test(href)) {
                      window.__auraZipExport.url = href;
                      window.__auraZipExport.status = 'url';
                      return;
                    }
                  }
                } catch (e) {}
                return origClick.apply(this, arguments);
              };
            }
            window.__auraZipExport.armed = true;
            return JSON.stringify({ ok: true });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Clicks the Code pane's Download ZIP / Export button inside AI Studio. */
    fun clickExportZipScript(): String = """
        (function() {
          try {
            function visible(el) {
              return !!(el && (el.offsetParent !== null || (el.getClientRects && el.getClientRects().length > 0)));
            }
            function labelOf(el) {
              return (String(el.innerText || el.textContent || '') + ' ' + String(el.getAttribute('aria-label') || '') + ' ' + String(el.getAttribute('title') || '')).replace(/\s+/g, ' ').trim();
            }
            var zipRegex = /download\s*(?:app|code|zip|project)|export\s*(?:to\s*)?zip|download\s*as\s*zip/i;
            // Prioritize an open CDK overlay menu so a second call picks the ZIP menu item instead of closing the menu.
            var overlayBtns = document.querySelectorAll('.cdk-overlay-pane button, .cdk-overlay-pane a, .cdk-overlay-pane [role="menuitem"]');
            for (var o = 0; o < overlayBtns.length; o++) {
              var ob = overlayBtns[o];
              if (!visible(ob) || ob.disabled) continue;
              var ol = labelOf(ob);
              if (zipRegex.test(ol) || /\bzip\b/i.test(ol)) {
                ob.click();
                return JSON.stringify({ ok: true, label: ol });
              }
            }
            var btns = document.querySelectorAll('button, a, [role="menuitem"]');
            for (var i = 0; i < btns.length; i++) {
              var b = btns[i];
              if (!visible(b) || b.disabled) continue;
              var label = labelOf(b);
              if (zipRegex.test(label)) {
                b.click();
                return JSON.stringify({ ok: true, label: label });
              }
            }
            for (var j = 0; j < btns.length; j++) {
              var b2 = btns[j];
              if (!visible(b2) || b2.disabled) continue;
              var aria2 = String(b2.getAttribute('aria-label') || b2.getAttribute('title') || '').trim();
              if (/^download${'$'}/i.test(aria2) || /^export${'$'}/i.test(aria2)) {
                b2.click();
                return JSON.stringify({ ok: true, label: aria2, openedMenu: true });
              }
            }
            return JSON.stringify({ ok: false, error: 'Download ZIP button not found on AI Studio page' });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e && e.message || e) });
          }
        })();
    """.trimIndent()

    /** Returns metadata (no base64 body) for the active ZIP export capture. */
    fun zipExportMetaScript(): String = """
        (function() {
          var z = window.__auraZipExport;
          if (!z) return JSON.stringify({ status: 'idle', fileName: '', size: 0, url: '', error: '' });
          return JSON.stringify({
            status: z.status || 'idle',
            fileName: z.fileName || 'ai-studio-project.zip',
            size: (z.base64 ? z.base64.length : (z.size || 0)),
            url: z.url || '',
            error: z.error || ''
          });
        })();
    """.trimIndent()

    /** Reads a safe base64 slice from `window.__auraZipExport.base64`. */
    fun zipExportChunkScript(offset: Int, length: Int): String = """
        (function() {
          var z = window.__auraZipExport;
          if (!z || !z.base64) return '';
          return z.base64.slice($offset, ${offset + length});
        })();
    """.trimIndent()

    /** Disarms ZIP capture and frees buffered base64 memory. */
    fun clearZipExportScript(): String = """
        (function() {
          if (window.__auraZipExport) {
            window.__auraZipExport.armed = false;
            window.__auraZipExport.base64 = '';
            window.__auraZipExport.status = 'idle';
          }
          window.__auraBlobMap = {};
          return 'ok';
        })();
    """.trimIndent()

    /** Parses repository list returned by `readGitHubReposScript()`. Returns `(needsAuth, repos)`. */
    fun parseGitHubReposJson(raw: String): Pair<Boolean, List<AiStudioGitHubRepo>> {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty()) return false to emptyList()
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return false to emptyList()
            val needsAuth = obj["needsAuth"]?.jsonPrimitive?.booleanOrNull ?: false
            val arr = obj["repos"] as? JsonArray ?: return needsAuth to emptyList()
            val list = arr.mapIndexedNotNull { i, el ->
                val item = el as? JsonObject ?: return@mapIndexedNotNull null
                val name = item["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) return@mapIndexedNotNull null
                AiStudioGitHubRepo(
                    name = name,
                    branch = item["branch"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    index = item["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: i
                )
            }
            needsAuth to list
        }.getOrDefault(false to emptyList())
    }

    /** Parses version history list returned by `readVersionsScript()`. */
    fun parseVersionsJson(raw: String): List<AiStudioVersionItem> {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty()) return emptyList()
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return emptyList()
            val arr = obj["items"] as? JsonArray ?: return emptyList()
            arr.mapIndexedNotNull { i, el ->
                val item = el as? JsonObject ?: return@mapIndexedNotNull null
                val label = item["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (label.isEmpty()) return@mapIndexedNotNull null
                AiStudioVersionItem(
                    label = label,
                    subtitle = item["subtitle"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    index = item["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: i
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Parses instructions text returned by `readInstructionsScript()`. */
    fun parseInstructionsJson(raw: String): String? {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            if (obj["ok"]?.jsonPrimitive?.booleanOrNull == false) return null
            obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrNull()
    }

    /** Parses integrations list returned by `readIntegrationsScript()`. */
    fun parseIntegrationsJson(raw: String): List<AiStudioIntegrationItem> {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty()) return emptyList()
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return emptyList()
            val arr = obj["items"] as? JsonArray ?: return emptyList()
            arr.mapIndexedNotNull { i, el ->
                val item = el as? JsonObject ?: return@mapIndexedNotNull null
                val name = item["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) return@mapIndexedNotNull null
                AiStudioIntegrationItem(
                    name = name,
                    description = item["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    connected = item["connected"]?.jsonPrimitive?.booleanOrNull ?: false,
                    index = item["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: i
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Parses metadata returned by `zipExportMetaScript()`. */
    fun parseZipMetaJson(raw: String): AiStudioZipMeta {
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isEmpty()) return AiStudioZipMeta(status = "idle")
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return AiStudioZipMeta(status = "idle")
            AiStudioZipMeta(
                status = obj["status"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "idle" },
                fileName = obj["fileName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "ai-studio-project.zip" },
                size = obj["size"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                error = obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            )
        }.getOrDefault(AiStudioZipMeta(status = "idle"))
    }
}
