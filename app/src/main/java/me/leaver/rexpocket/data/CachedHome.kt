package me.leaver.rexpocket.data

import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** Display-only rows. Never seed the control connection with cached pane IDs or revisions. */
internal data class CachedHome(
    val sessions: List<ListedSession> = emptyList(),
    val views: Map<String, SessionView> = emptyMap(),
) {
    // Bootstrap lists all sessions before their individual views arrive. Preserve only those
    // still listed, and replace a previously populated view even if the new one has no tabs.
    fun refreshed(state: PocketState): CachedHome {
        val next = buildMap {
            for (session in state.sessions) {
                val id = session.id
                val view = if (state.hasFreshView(id)) state.views[id]?.toCached(session.label) else views[id]
                if (view != null) put(id, view)
            }
        }
        return CachedHome(state.sessions, next)
    }

    // Extend the original array of id/label pairs. Omit terminal contents, paths and owners.
    fun encode(): String = JSONArray().apply {
        for (session in sessions) {
            val item = JSONObject().put("id", session.id).put("label", session.label)
            views[session.id]?.let { view ->
                val tabs = JSONArray()
                for (tab in view.windows) {
                    tabs.put(JSONObject().put("id", tab.id).put("label", tab.label)
                        .put("panes", JSONArray(tab.blocks.map { it.id })))
                }
                item.put("tabs", tabs)
            }
            put(item)
        }
    }.toString()

    companion object {
        private fun SessionView.toCached(label: String): SessionView = SessionView(
            revision = 0,
            sessionId = sessionId,
            label = label,
            activeWindowId = null,
            windows = windows.map { tab ->
                WindowInfo(
                    id = tab.id,
                    label = tab.label,
                    focusedBlockId = null,
                    zoomedBlockId = null,
                    blocks = tab.blocks.map { BlockInfo(it.id, "", null, null, null) },
                )
            },
        )

        fun decode(raw: String): CachedHome {
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return CachedHome()
            val sessions = mutableListOf<ListedSession>()
            val views = mutableMapOf<String, SessionView>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                val label = item.optString("label")
                sessions.add(ListedSession(id, label))
                val tabs = item.optJSONArray("tabs") ?: continue
                val windows = buildList {
                    for (j in 0 until tabs.length()) {
                        val tab = tabs.optJSONObject(j) ?: continue
                        val tabId = tab.optString("id").takeIf { it.isNotBlank() } ?: continue
                        val panes = tab.optJSONArray("panes") ?: continue
                        val blocks = buildList {
                            for (k in 0 until panes.length()) {
                                val paneId = panes.optString(k).takeIf { it.isNotBlank() } ?: continue
                                add(BlockInfo(paneId, "", null, null, null))
                            }
                        }
                        add(WindowInfo(tabId, tab.optString("label"), null, null, blocks))
                    }
                }
                views[id] = SessionView(0, id, label, null, windows)
            }
            return CachedHome(sessions, views)
        }
    }
}
