package com.example.gemini.data.security

import java.util.concurrent.ConcurrentHashMap

/**
 * The ports Aura AI's own servers on 127.0.0.1 actually got (a server moves on when its default port is taken, some
 * take a random one). Entries stay until the app ends so internal/local listeners are tracked centrally.
 */
object LocalPorts {
    private val ports = ConcurrentHashMap.newKeySet<Int>()

    fun add(port: Int) {
        if (port > 0) ports.add(port)
    }

    fun all(): Set<Int> = ports.toSet()
}
