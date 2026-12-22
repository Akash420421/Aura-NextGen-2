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
    val done: Boolean
)

/**
 * Pure, self-contained JavaScript builders and tolerant JSON parsers for driving the
 * Google AI Studio Build page (`https://aistudio.google.com/app/build`) inside a hidden WebView.
 */
object AiStudioPageScript {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val staticModels: List<AiStudioModel> = listOf(
        AiStudioModel(id = "gemini-2.5-pro", label = "Gemini 2.5 Pro"),
        AiStudioModel(id = "gemini-2.5-flash", label = "Gemini 2.5 Flash"),
        AiStudioModel(id = "gemini-3-flash", label = "Gemini 3 Flash")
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

    /** Sets the Build page composer value and submits it via `input` + `keydown` + click fallback. */
    fun sendScript(text: String): String {
        val literal = jsString(text)
        return """
            (function() {
              try {
                var msg = $literal;
                var selectors = [
                  'textarea[aria-label*="prompt" i]',
                  'textarea[placeholder*="prompt" i]',
                  'textarea[placeholder*="build" i]',
                  'textarea[placeholder*="describe" i]',
                  'ms-autosize-textarea textarea',
                  'textarea',
                  '[contenteditable="true"][role="textbox"]',
                  '[contenteditable="true"]'
                ];
                var el = null;
                for (var i = 0; i < selectors.length; i++) {
                  var cand = document.querySelector(selectors[i]);
                  if (cand && !cand.disabled) { el = cand; break; }
                }
                if (!el) return JSON.stringify({ ok: false, error: 'Composer not found on AI Studio page' });
                if (window.__auraAiStudioCaptureReset) { window.__auraAiStudioCaptureReset(); }
                el.focus();
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                  var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (setter && setter.set) setter.set.call(el, msg);
                  else el.value = msg;
                } else {
                  el.textContent = msg;
                }
                el.dispatchEvent(new Event('input', { bubbles: true, cancelable: true }));
                el.dispatchEvent(new Event('change', { bubbles: true, cancelable: true }));
                el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                var runBtn = document.querySelector(
                  'button[aria-label*="run" i], button[aria-label*="send" i], button[type="submit"], run-button button'
                );
                if (runBtn && !runBtn.disabled) {
                  runBtn.click();
                }
                return JSON.stringify({ ok: true });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /**
     * Installs a `MutationObserver` on the AI Studio reply container and emits incremental text deltas
     * to `window.__auraBridge.onDelta(chunk)` and completion to `window.__auraBridge.onDone()`.
     */
    fun captureScript(): String = """
        (function() {
          ${bridgeInitScript()}
          var state = window.__auraAiStudioCaptureState || {
            lastText: '',
            lastCount: 0,
            lastChangeAt: 0,
            sawOutput: false,
            doneSent: false,
            observer: null,
            timer: null
          };
          window.__auraAiStudioCaptureState = state;

          function getReplyNodes() {
            var nodes = document.querySelectorAll(
              '[data-turn-role="Model"], .model-prompt-container, ms-chat-turn[data-role="model"], .chat-turn-container.model, [class*="model-response"], [class*="assistant-message"], main article'
            );
            return nodes;
          }

          function readLatestText() {
            var nodes = getReplyNodes();
            if (!nodes || nodes.length === 0) return '';
            var last = nodes[nodes.length - 1];
            return String(last.innerText || last.textContent || '').trimStart();
          }

          function isGenerating() {
            return !!document.querySelector(
              'button[aria-label*="stop" i], button[aria-label*="cancel" i], [data-test-id="stop-button"], mat-progress-bar, [role="progressbar"]'
            );
          }

          function flush() {
            try {
              var nodes = getReplyNodes();
              var count = nodes ? nodes.length : 0;
              var current = readLatestText();
              if (count > state.lastCount && current.length > 0 && current !== state.lastText) {
                state.lastText = '';
              }
              state.lastCount = count;
              if (current && current.length > state.lastText.length && current.indexOf(state.lastText) === 0) {
                var delta = current.slice(state.lastText.length);
                if (delta.length > 0) {
                  state.lastText = current;
                  state.sawOutput = true;
                  state.doneSent = false;
                  state.lastChangeAt = Date.now();
                  window.__auraBridge.onDelta(delta);
                }
              } else if (current && current !== state.lastText) {
                if (state.lastText.length === 0) {
                  state.lastText = current;
                  state.sawOutput = true;
                  state.doneSent = false;
                  state.lastChangeAt = Date.now();
                  window.__auraBridge.onDelta(current);
                } else if (current.length > state.lastText.length) {
                  var prefix = 0;
                  var max = Math.min(state.lastText.length, current.length);
                  while (prefix < max && state.lastText.charCodeAt(prefix) === current.charCodeAt(prefix)) prefix++;
                  var fresh = current.slice(prefix);
                  state.lastText = current;
                  if (fresh.length > 0) {
                    state.sawOutput = true;
                    state.doneSent = false;
                    state.lastChangeAt = Date.now();
                    window.__auraBridge.onDelta(fresh);
                  }
                }
              }
              if (state.sawOutput && !state.doneSent && !isGenerating() && (Date.now() - state.lastChangeAt) > 1200) {
                state.doneSent = true;
                window.__auraBridge.onDone();
              }
            } catch (e) {}
          }

          window.__auraAiStudioCaptureReset = function() {
            var nodes = getReplyNodes();
            state.lastCount = nodes ? nodes.length : 0;
            state.lastText = readLatestText();
            state.sawOutput = false;
            state.doneSent = false;
            state.lastChangeAt = Date.now();
            window.__auraAiStudioEvents = [];
          };

          if (state.observer) {
            try { state.observer.disconnect(); } catch (e) {}
          }
          if (state.timer) {
            try { clearInterval(state.timer); } catch (e) {}
          }
          var root = document.querySelector('main, [role="main"]') || document.body || document.documentElement;
          state.observer = new MutationObserver(flush);
          state.observer.observe(root, { childList: true, subtree: true, characterData: true });
          state.timer = setInterval(flush, 350);
          return 'ok';
        })();
    """.trimIndent()

    /** Reads model-picker entries from the page as JSON `[{"id":"...","label":"..."}]`. */
    fun modelsScript(): String = """
        (function() {
          try {
            var out = [];
            var seen = {};
            var items = document.querySelectorAll(
              '[data-model-id], [role="option"], mat-option, [role="menuitemradio"], ms-model-selector button'
            );
            for (var i = 0; i < items.length; i++) {
              var el = items[i];
              var label = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
              if (!label || label.length > 80) continue;
              if (!/gemini|learnlm|gemma|imagen|veo/i.test(label) && !el.getAttribute('data-model-id')) continue;
              var id = el.getAttribute('data-model-id') || label.toLowerCase().replace(/[^a-z0-9.\-_]+/g, '-').replace(/^-+|-+$/g, '');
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

    /** Selects a model in the AI Studio model picker by matching `data-model-id` or text label. */
    fun setModelScript(modelId: String): String {
        val target = jsString(modelId)
        return """
            (function() {
              try {
                var target = $target;
                var lower = target.toLowerCase();
                var trigger = document.querySelector('ms-model-selector button, button[aria-label*="model" i]');
                var direct = document.querySelector('[data-model-id="' + target.replace(/"/g, '') + '"]');
                if (direct) {
                  direct.click();
                  return JSON.stringify({ ok: true, id: target });
                }
                if (trigger) trigger.click();
                var items = document.querySelectorAll('[role="option"], mat-option, [role="menuitemradio"], [data-model-id]');
                for (var i = 0; i < items.length; i++) {
                  var el = items[i];
                  var id = String(el.getAttribute('data-model-id') || '').toLowerCase();
                  var label = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  var slug = label.replace(/[^a-z0-9.\-_]+/g, '-');
                  if (id === lower || slug === lower || label.indexOf(lower) >= 0) {
                    el.click();
                    return JSON.stringify({ ok: true, id: target });
                  }
                }
                return JSON.stringify({ ok: false, error: 'Model option not found' });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
    }

    /** Reads plan/account indicator text from the page as JSON. */
    fun readPlanScript(): String = """
        (function() {
          try {
            var candidates = document.querySelectorAll(
              '[aria-label*="plan" i], [aria-label*="tier" i], [aria-label*="billing" i], [aria-label*="Google Account" i], .tier-badge, [class*="plan-badge"]'
            );
            var parts = [];
            var seen = {};
            for (var i = 0; i < candidates.length && parts.length < 3; i++) {
              var txt = String(candidates[i].getAttribute('aria-label') || candidates[i].innerText || '').replace(/\s+/g, ' ').trim();
              if (!txt || txt.length > 100 || seen[txt]) continue;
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
            AiStudioDelta(text = text, done = done)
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
