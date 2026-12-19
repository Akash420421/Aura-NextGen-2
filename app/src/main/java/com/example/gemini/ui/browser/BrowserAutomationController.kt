package com.example.gemini.ui.browser

import android.os.Handler
import android.os.Looper

/** Extension-owned automation leases. Expiring leases also recover input after a worker crashes. */
object BrowserAutomationController {
    private const val BUSY_LEASE_MS = 60_000L
    private const val LOCK_LEASE_MS = 180_000L
    private val handler = Handler(Looper.getMainLooper())
    private val busy = mutableMapOf<String, MutableMap<String, Long>>()
    private val locks = mutableMapOf<String, MutableMap<String, Long>>()

    fun update(tab: BrowserTabSession, owner: String, working: Boolean? = null, locked: Boolean? = null) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val now = System.currentTimeMillis()
        if (working != null) {
            val owners = busy.getOrPut(tab.id) { mutableMapOf() }
            if (working) owners[owner] = now + BUSY_LEASE_MS else owners.remove(owner)
        }
        if (locked != null) {
            val owners = locks.getOrPut(tab.id) { mutableMapOf() }
            if (locked) owners[owner] = now + LOCK_LEASE_MS else owners.remove(owner)
        }
        sync(tab)
        handler.postDelayed({ sync(tab) }, BUSY_LEASE_MS + 1_000L)
        if (locked == true) {
            handler.postDelayed({ sync(tab) }, LOCK_LEASE_MS + 1_000L)
        }
    }

    private fun sync(tab: BrowserTabSession) {
        val now = System.currentTimeMillis()
        busy[tab.id]?.entries?.removeAll { it.value < now }
        locks[tab.id]?.entries?.removeAll { it.value < now }
        tab.aiBusy = !busy[tab.id].isNullOrEmpty()
        tab.aiLocked = !locks[tab.id].isNullOrEmpty()
        if (!tab.aiLocked) tab.userUnlocked = false
        BrowserSessionManager.instance.setAutomationInput(tab, tab.aiBusy)
    }

    fun release(owner: String) {
        handler.post {
            busy.values.forEach { it.remove(owner) }
            locks.values.forEach { it.remove(owner) }
            BrowserSessionManager.instance.tabs.forEach { sync(it) }
        }
    }
}
