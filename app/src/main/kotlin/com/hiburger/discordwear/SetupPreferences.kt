package com.hiburger.discordwear

import android.content.Context
import androidx.core.content.edit

object SetupPreferences {
    private const val PREFS_NAME = "discord_wear_prefs"
    private const val KEY_TOKEN = "discord_token"
    private const val KEY_SEND_ANIMATED_AS_GIF = "send_animated_emoji_as_gif"
    private const val KEY_SPOILER_REVEAL_ON_TAP = "spoiler_reveal_on_tap"
    private const val KEY_SHOW_MENTION_BADGES = "show_mention_badges"
    private const val KEY_COMPACT_MODE = "compact_mode"
    private const val KEY_NOTIF_ENABLED = "notifications_enabled"
    private const val KEY_NOTIF_DMS = "notifications_dms"
    private const val KEY_NOTIF_MENTIONS = "notifications_mentions"
    private const val KEY_MOCK_MODE = "mock_mode"

    // some fun.... (pun intented)

    fun saveToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putString(KEY_TOKEN, token) }
    }

    fun getToken(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, null)

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_TOKEN) }
    }

    fun getSendAnimatedAsGif(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEND_ANIMATED_AS_GIF, true)

    fun setSendAnimatedAsGif(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SEND_ANIMATED_AS_GIF, value) }
    }

    fun getSpoilerRevealOnTap(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SPOILER_REVEAL_ON_TAP, true)

    fun setSpoilerRevealOnTap(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SPOILER_REVEAL_ON_TAP, value) }
    }

    fun getShowMentionBadges(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_MENTION_BADGES, true)

    fun setShowMentionBadges(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SHOW_MENTION_BADGES, value) }
    }

    fun getCompactMode(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COMPACT_MODE, false)

    fun setCompactMode(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_COMPACT_MODE, value) }
    }

    fun setMockMode(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_MOCK_MODE, value) }
    }

    fun isMockMode(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MOCK_MODE, false)

    private const val KEY_SELF_STATUS = "self_status"

    fun getSelfStatus(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELF_STATUS, "online") ?: "online"

    fun setSelfStatus(context: Context, status: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putString(KEY_SELF_STATUS, status) }
    }

    fun isSetupComplete(context: Context): Boolean =
        getToken(context) != null || isMockMode(context)

    fun isNotificationsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_ENABLED, true)

    fun setNotificationsEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_NOTIF_ENABLED, value) }
    }

    fun isNotifyDms(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_DMS, true)

    fun setNotifyDms(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_NOTIF_DMS, value) }
    }

    fun isNotifyMentions(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_MENTIONS, true)

    fun setNotifyMentions(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_NOTIF_MENTIONS, value) }
    }

    private const val KEY_PINNED_SERVERS = "pinned_servers"

    fun getPinnedServers(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PINNED_SERVERS, emptySet()) ?: emptySet()

    fun setPinnedServers(context: Context, ids: Set<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putStringSet(KEY_PINNED_SERVERS, ids) }
    }

    fun togglePinnedServer(context: Context, guildId: String): Boolean {
        val current = getPinnedServers(context).toMutableSet()
        val pinned = if (current.contains(guildId)) {
            current.remove(guildId); false
        } else {
            current.add(guildId); true
        }
        setPinnedServers(context, current)
        return pinned
    }

    private const val KEY_HIDDEN_SERVERS = "hidden_servers"

    fun getHiddenServers(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN_SERVERS, emptySet()) ?: emptySet()

    fun setHiddenServers(context: Context, ids: Set<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putStringSet(KEY_HIDDEN_SERVERS, ids) }
    }

    fun toggleHiddenServer(context: Context, guildId: String): Boolean {
        val current = getHiddenServers(context).toMutableSet()
        val hidden = if (current.contains(guildId)) {
            current.remove(guildId); false
        } else {
            current.add(guildId); true
        }
        setHiddenServers(context, current)
        return hidden
    }

    private const val KEY_HIDDEN_DMS = "hidden_dms"

    fun getHiddenDms(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN_DMS, emptySet()) ?: emptySet()

    fun setHiddenDms(context: Context, ids: Set<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putStringSet(KEY_HIDDEN_DMS, ids) }
    }

    fun toggleHiddenDm(context: Context, channelId: String): Boolean {
        val current = getHiddenDms(context).toMutableSet()
        val hidden = if (current.contains(channelId)) {
            current.remove(channelId); false
        } else {
            current.add(channelId); true
        }
        setHiddenDms(context, current)
        return hidden
    }

    private const val KEY_PINNED_DMS = "pinned_dms"

    fun getPinnedDms(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PINNED_DMS, emptySet()) ?: emptySet()

    fun setPinnedDms(context: Context, ids: Set<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putStringSet(KEY_PINNED_DMS, ids) }
    }

    fun togglePinnedDm(context: Context, channelId: String): Boolean {
        val current = getPinnedDms(context).toMutableSet()
        val pinned = if (current.contains(channelId)) {
            current.remove(channelId); false
        } else {
            current.add(channelId); true
        }
        setPinnedDms(context, current)
        return pinned
    }

    fun clearDiscordCache(context: Context) {
        val cache = context.getSharedPreferences("discord_wear_cache", Context.MODE_PRIVATE)
        cache.edit { clear() }
    }

    fun clearAll(context: Context) {
        clearToken(context)
        clearDiscordCache(context)
        setMockMode(context, false)
    }
}
