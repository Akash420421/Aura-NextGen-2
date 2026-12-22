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
    val error: String? = null
)

/** Result returned by a JS helper script that reports `{ok, error, busy, pending}`. */
data class AiStudioScriptResult(
    val ok: Boolean,
    val error: String? = null,
    val busy: Boolean = false,
    val pending: Boolean = false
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
                  state.doneSent = true;
                  clearArmedStorage();
                  if (window.__auraBridge && typeof window.__auraBridge.onError === 'function') {
                    window.__auraBridge.onError(errText);
                  }
                }
                return;
              }
              var current = readLatestText();
              if (current && current !== state.lastText) {
                if (state.lastText.length === 0) {
                  state.lastText = current;
                  state.sawOutput = true;
                  state.doneSent = false;
                  state.lastChangeAt = Date.now();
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
              if (state.sawOutput && !state.doneSent && !isGenerating() && (Date.now() - state.lastChangeAt) > 1500) {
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
            state.baseline = typeof baseline === 'number' ? baseline : count;
            state.useMarker = true;
            state.armedAt = Date.now();
            state.lastChangeAt = state.armedAt;
            state.lastText = '';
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

    /** Reads plan/account indicator text from the page as JSON. */
    fun readPlanScript(): String = """
        (function() {
          try {
            var candidates = document.querySelectorAll(
              '.account-switcher-button, [aria-label*="plan" i], [aria-label*="tier" i], [aria-label*="billing" i], [aria-label*="Google Account" i], .tier-badge, [class*="plan-badge"]'
            );
            var parts = [];
            var seen = {};
            for (var i = 0; i < candidates.length && parts.length < 3; i++) {
              var el = candidates[i];
              var text = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
              var aria = String(el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
              var txt = '';
              if (text && /pro|ultra|trial|free|paid|plan|tier/i.test(text) && text.length <= 100) txt = text;
              else if (aria && aria.length <= 100) txt = aria;
              else if (text && text.length <= 100) txt = text;
              if (!txt || seen[txt]) continue;
              seen[txt] = true;
              parts.push(txt);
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

    /** Tolerant parser for delta payloads `{"text":"...","done":false}` or null on invalid input. */
    fun mapDeltaPayload(raw: String): AiStudioDelta? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val done = obj["done"]?.jsonPrimitive?.booleanOrNull ?: false
            val error = obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            AiStudioDelta(text = text, done = done, error = error)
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

    /** Extracts plan string from `readPlanScript()` JSON result. */
    fun parsePlanJson(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            obj["plan"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
