package io.astrbot.android.core

enum class ChatKind(val label: String) {
    PRIVATE("私聊"),
    GROUP("群聊"),
}

/** One chat session shown by the App chat settings page (merged from NapCat and AstrBot). */
data class ChatSessionItem(
    val umo: String,
    val kind: ChatKind,
    val platform: String = "",
    val sessionId: String = "",
    val displayName: String = "",
    val customName: String = "",
    val autoName: String = "",
    val sessionEnabled: Boolean = true,
    val llmEnabled: Boolean = true,
    val ttsEnabled: Boolean = true,
    val personaId: String? = null,
    val chatProviderId: String? = null,
    val hasHistory: Boolean = false,
    val fromNapCat: Boolean = false,
    val fromAstrBot: Boolean = false,
) {
    val label: String get() = customName.ifBlank { autoName.ifBlank { displayName.ifBlank { sessionId.ifBlank { umo } } } }
}

object ChatSessionListMerger {
    const val GROUP_MESSAGE_TYPE = "GroupMessage"
    const val FRIEND_MESSAGE_TYPE = "FriendMessage"

    fun buildUmo(platformId: String, kind: ChatKind, sessionId: String): String =
        "$platformId:${if (kind == ChatKind.GROUP) GROUP_MESSAGE_TYPE else FRIEND_MESSAGE_TYPE}:$sessionId"

    fun kindOf(messageType: String): ChatKind =
        if (messageType.contains("group", ignoreCase = true)) ChatKind.GROUP else ChatKind.PRIVATE

    fun merge(
        napCatPlatformId: String,
        friends: List<Pair<String, String>>,
        groups: List<Pair<String, String>>,
        astrBot: List<ChatSessionItem>,
    ): List<ChatSessionItem> {
        val byUmo = linkedMapOf<String, ChatSessionItem>()
        for (item in astrBot) {
            if (item.umo.isBlank()) continue
            byUmo[item.umo] = item.copy(fromAstrBot = true)
        }
        fun addContacts(contacts: List<Pair<String, String>>, kind: ChatKind) {
            for ((rawId, rawName) in contacts) {
                val id = rawId.trim()
                if (id.isBlank() || id.length > 64) continue
                val name = rawName.trim().take(255)
                val umo = buildUmo(napCatPlatformId, kind, id)
                val existing = byUmo[umo]
                if (existing != null) {
                    byUmo[umo] = existing.copy(
                        kind = kind,
                        platform = existing.platform.ifBlank { napCatPlatformId },
                        sessionId = existing.sessionId.ifBlank { id },
                        displayName = existing.displayName.ifBlank { name },
                        autoName = existing.autoName.ifBlank { name },
                        fromNapCat = true,
                    )
                } else {
                    byUmo[umo] = ChatSessionItem(
                        umo = umo,
                        kind = kind,
                        platform = napCatPlatformId,
                        sessionId = id,
                        displayName = name,
                        autoName = name,
                        fromNapCat = true,
                    )
                }
            }
        }
        addContacts(friends, ChatKind.PRIVATE)
        addContacts(groups, ChatKind.GROUP)
        return byUmo.values.sortedWith(
            compareBy<ChatSessionItem>({ it.kind.ordinal }, { it.label.lowercase() }, { it.umo }),
        )
    }

    fun filter(items: List<ChatSessionItem>, kind: ChatKind?, query: String): List<ChatSessionItem> {
        val q = query.trim().lowercase()
        return items.filter { item ->
            (kind == null || item.kind == kind) &&
                (q.isEmpty() || listOf(item.umo, item.label, item.displayName, item.customName, item.autoName, item.sessionId)
                    .any { it.lowercase().contains(q) })
        }
    }
}
