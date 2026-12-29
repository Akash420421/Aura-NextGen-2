package com.example.gemini.data.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DmChatListShapingTest {

    @Test
    fun shapesRowsWithExplicitUnreadAndUnknownUnread() {
        val nodes = listOf(
            // Row 0 with explicit unread badge "2"
            ChatListShaper.NodeInput(10, "", "", "com.instagram.android:id/row_inbox_container", 0, 200, 1080, 360, true),
            ChatListShaper.NodeInput(11, "Asha", "", "com.instagram.android:id/thread_title", 180, 220, 420, 270, false),
            ChatListShaper.NodeInput(12, "Bhej diya", "", "", 180, 280, 680, 330, false),
            ChatListShaper.NodeInput(13, "10:24", "", "", 880, 220, 1020, 260, false),
            ChatListShaper.NodeInput(14, "2", "", "", 930, 280, 990, 330, false),
            // Row 1 without unread badge -> must say unknown
            ChatListShaper.NodeInput(20, "", "", "com.instagram.android:id/row_inbox_container", 0, 390, 1080, 550, true),
            ChatListShaper.NodeInput(21, "Rahul", "", "com.instagram.android:id/thread_title", 180, 410, 420, 460, false),
            ChatListShaper.NodeInput(22, "Call me later", "", "", 180, 470, 680, 520, false),
            ChatListShaper.NodeInput(23, "Yesterday", "", "", 840, 410, 1030, 450, false)
        )

        val out = ChatListShaper.shape("com.instagram.android", "Messages", 1080, nodes)
        assertNotNull(out)
        assertTrue(out!!.startsWith("[CHAT_LIST] rows=2"))
        assertTrue(out.contains("row0 [#10] top=true sender=\"Asha\""))
        assertTrue(out.contains("preview=\"Bhej diya\""))
        assertTrue(out.contains("time=\"10:24\""))
        assertTrue(out.contains("unread=2"))
        assertTrue(out.contains("row1 [#20] sender=\"Rahul\""))
        assertTrue(out.contains("unread=unknown"))
    }

    @Test
    fun capsAtEightRowsAndReturnsNullOnNonChatScreen() {
        val nonChat = listOf(
            ChatListShaper.NodeInput(1, "Like", "", "com.instagram.android:id/like_button", 900, 1200, 1000, 1300, true)
        )
        assertNull(ChatListShaper.shape("com.instagram.android", "Reels", 1080, nonChat))

        val many = buildList {
            repeat(12) { i ->
                val top = 200 + i * 160
                add(ChatListShaper.NodeInput(100 + i * 2, "", "", "row_inbox", 0, top, 1080, top + 130, true))
                add(ChatListShaper.NodeInput(101 + i * 2, "User$i", "", "", 160, top + 20, 500, top + 70, false))
            }
        }
        val rows = ChatListShaper.shapeRows(1080, many)
        assertEquals(ChatListShaper.MAX_ROWS, rows.size)
    }
}
