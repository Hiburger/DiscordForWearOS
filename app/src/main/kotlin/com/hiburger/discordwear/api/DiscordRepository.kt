package com.hiburger.discordwear.api

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import com.hiburger.discordwear.SetupPreferences

// A message worth notifying the user about (a DM or a mention)
data class MessageNotification(
    val channelId: String,
    val channelName: String?,
    val guildId: String?,
    val guildName: String?,
    val authorName: String,
    val content: String,
    val isDm: Boolean
)

// A MutableMap<String, String> that writes through to SharedPreferences so
// entries survive process death (used for channel name/guild lookups).
private class PersistedStringMap(private val prefs: SharedPreferences?, private val key: String) {
    private val map: MutableMap<String, String> = run {
        val m = linkedMapOf<String, String>()
        val p = prefs
        if (p != null) runCatching {
            val json = JSONObject(p.getString(key, "{}") ?: "{}")
            for (k in json.keys()) m[k] = json.optString(k)
        }
        m
    }

    operator fun get(k: String): String? = synchronized(map) { map[k] }
    operator fun set(k: String, v: String) = synchronized(map) {
        map[k] = v
        persist()
    }

    fun toMap(): Map<String, String> = synchronized(map) { map.toMap() }

    private fun persist() {
        val p = prefs ?: return
        val json = JSONObject()
        for ((k, v) in map) json.put(k, v)
        p.edit().putString(key, json.toString()).apply()
    }
}

class DiscordRepository(token: String, private val context: Context? = null, val mock: Boolean = false) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val rest = DiscordRestClient(token)
    private val gateway = DiscordGateway(token)

    private val prefs: SharedPreferences? = context?.getSharedPreferences("discord_wear_cache", Context.MODE_PRIVATE)

    // Registered while connected; wakes the gateway when a usable network
    // comes back so it can stop polling while the watch is offline.
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _currentUser = MutableStateFlow<DiscordUser?>(null)
    val currentUser: StateFlow<DiscordUser?> = _currentUser.asStateFlow()

    @Volatile
    private var currentUserId: String? = null

    private val _guilds = MutableStateFlow<List<Guild>>(loadCachedGuilds())
    val guilds: StateFlow<List<Guild>> = _guilds.asStateFlow()

    private val _dmChannels = MutableStateFlow<List<Channel>>(loadCachedDmChannels())
    val dmChannels: StateFlow<List<Channel>> = _dmChannels.asStateFlow()

    private val _messages = MutableStateFlow<Map<String, List<DiscordMessage>>>(emptyMap())
    val messages: StateFlow<Map<String, List<DiscordMessage>>> = _messages.asStateFlow()

    private val _typing = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val typing: StateFlow<Map<String, Set<String>>> = _typing.asStateFlow()

    private val _pings = MutableStateFlow<List<Ping>>(emptyList())
    val pings: StateFlow<List<Ping>> = _pings.asStateFlow()

    private val _readState = MutableStateFlow<Map<String, ChannelUnreadState>>(emptyMap())
    val readState: StateFlow<Map<String, ChannelUnreadState>> = _readState.asStateFlow()

    val totalMentionCount: StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(0).also {}.let {
        _readState
    }.let { MutableStateFlow(0) }
    private val _totalMentions = kotlinx.coroutines.flow.MutableStateFlow(0)
    val totalMentions: StateFlow<Int> = _totalMentions.asStateFlow()
    private val emojiCache = object : LinkedHashMap<String, List<GuildEmoji>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<GuildEmoji>>?) =
            size > 10 // Keep max 10 guilds' emojis in cache
    }
    private val stickerCache = object : LinkedHashMap<String, List<StickerItem>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<StickerItem>>?) =
            size > 10 // Keep max 10 guilds' stickers in cache
    }
    private val channelNameCache = PersistedStringMap(prefs, "channel_names")
    private val channelGuildCache = PersistedStringMap(prefs, "channel_guilds")
    private val memberRolesCache = object : LinkedHashMap<String, List<String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<String>>?) =
            size > 100 // Max 100 user role lookups cached
    }
    private val guildRolesCache = object : LinkedHashMap<String, List<GuildRole>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<GuildRole>>?) =
            size > 20 // Max 20 guilds' roles cached
    }
    private val typingJobs = mutableMapOf<String, Job>()
    private val lastSentAt = mutableMapOf<String, Long>()

    // Emitted for every inbound DM or mention that should raise a notification
    private val _notifications = MutableSharedFlow<MessageNotification>(extraBufferCapacity = 16)
    val notifications: MutableSharedFlow<MessageNotification> = _notifications

    // Channel currently on screen; notifications suppressed for it
    @Volatile
    var suppressNotificationsFor: String? = null

    fun slowModeRemainingSeconds(channelId: String): Int {
        val ch = channelCache[channelId] ?: return 0
        val intervalMs = ch.slowModeSeconds * 1000L
        if (intervalMs <= 0) return 0
        val lastMs = lastSentAt[channelId] ?: return 0
        val elapsed = System.currentTimeMillis() - lastMs
        val remaining = intervalMs - elapsed
        return if (remaining > 0) ((remaining + 999) / 1000).toInt() else 0
    }

    fun getSlowModeSeconds(channelId: String): Int =
        channelCache[channelId]?.slowModeSeconds ?: 0

    private val userDisplayNames = mutableMapOf<String, String>()
    private val myRolesByGuild = mutableMapOf<String, List<String>>()

    // Written from gateway/IO threads, read from UI threads; must be concurrent
    private val channelCache = java.util.concurrent.ConcurrentHashMap<String, Channel>()
    private val _presences = MutableStateFlow<Map<String, UserPresence>>(emptyMap())
    val presences: StateFlow<Map<String, UserPresence>> = _presences.asStateFlow()

    fun getPresence(userId: String): UserPresence? = _presences.value[userId]

    private fun statusFromWire(wire: String): OnlineStatus = when (wire) {
        "idle" -> OnlineStatus.IDLE
        "dnd" -> OnlineStatus.DND
        "invisible" -> OnlineStatus.INVISIBLE
        else -> OnlineStatus.ONLINE
    }

    /**
     * Updates our own presence (online/idle/dnd/invisible): persists the
     * choice, reflects it locally and broadcasts it over the gateway.
     */
    fun setSelfStatus(wire: String) {
        context?.let { SetupPreferences.setSelfStatus(it, wire) }
        currentUserId?.let { uid ->
            _presences.update { current -> current + (uid to UserPresence(uid, statusFromWire(wire))) }
        }
        if (!mock) gateway.updatePresence(wire)
    }

    val gatewayEvents = gateway.events

    fun getChannelNames(): Map<String, String> = channelNameCache.toMap()
    fun getChannelGuilds(): Map<String, String> = channelGuildCache.toMap()

    fun canSendMessage(channelId: String): Boolean {
        val channel = channelCache[channelId] ?: return true
        if (channel.type == ChannelType.GUILD_NEWS) return false
        val guildId = channel.guildId ?: return true
        val overwrites = channel.permissionOverwrites
        if (overwrites.isEmpty()) return true

        var allow = 0L
        var deny = 0L

        overwrites.firstOrNull { it.type == 0 && it.id == guildId }?.let {
            deny = deny or it.deny
            allow = allow or it.allow
        }

        val myRoles = myRolesByGuild[guildId] ?: emptyList()
        for (ow in overwrites.filter { it.type == 0 && it.id in myRoles }) {
            deny = deny or ow.deny
            allow = allow or ow.allow
        }

        if (allow and Permissions.SEND_MESSAGES != 0L) return true
        if (deny and Permissions.SEND_MESSAGES != 0L) return false
        return true
    }

    fun typingInChannel(channelId: String): StateFlow<Set<String>> =
        object : StateFlow<Set<String>> {
            override val value: Set<String>
                get() = _typing.value[channelId] ?: emptySet()
            override val replayCache: List<Set<String>>
                get() = listOf(value)

            override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<Set<String>>): Nothing {
                _typing.map { it[channelId] ?: emptySet() }.collect(collector)
                error("unreachable")
            }
        }

    fun connect() {
        if (mock) {
            seedMockData()
            return
        }
        gateway.isOnline = { isNetworkOnline() }
        registerNetworkWatch()
        gateway.connect()
        observeGatewayEvents()
        scope.launch { refreshCurrentUser() }
        scope.launch { refreshGuilds() }
        scope.launch { refreshDmChannels() }
        scope.launch {
            val cachedGuildIds = loadCachedGuilds().map { it.id }
            for (guildId in cachedGuildIds) {
                val groups = getCachedChannels(guildId) ?: continue
                groups.forEach { group ->
                    group.channels.forEach { ch ->
                        channelNameCache[ch.id] = ch.name
                        channelGuildCache[ch.id] = guildId
                    }
                }
            }
        }
    }

    fun disconnect() {
        unregisterNetworkWatch()
        gateway.disconnect()
    }

    private fun isNetworkOnline(): Boolean {
        val cm = context?.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun registerNetworkWatch() {
        val cm = context?.getSystemService(ConnectivityManager::class.java) ?: return
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                gateway.onNetworkAvailable()
            }
        }
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build(),
                cb
            )
            networkCallback = cb
        }
    }

    private fun unregisterNetworkWatch() {
        val cb = networkCallback ?: return
        networkCallback = null
        context?.getSystemService(ConnectivityManager::class.java)?.let {
            runCatching { it.unregisterNetworkCallback(cb) }
        }
    }
    fun refreshOnResume(activeChannelId: String?) {
        scope.launch {
            runCatching { refreshDmChannels() }
            if (activeChannelId != null) {
                runCatching { loadMessages(activeChannelId) }
            }
        }
    }

    suspend fun refreshCurrentUser() {
        rest.getCurrentUser().onSuccess {
            _currentUser.value = it
            currentUserId = it.id
        }
    }

    suspend fun refreshGuilds() {
        rest.getGuilds().onSuccess { list ->
            _guilds.value = list
            saveGuilds(list)
        }
    }

    suspend fun refreshDmChannels() {
        rest.getDmChannels().onSuccess { list ->
            _dmChannels.value = list
            list.forEach { ch -> channelNameCache[ch.id] = ch.displayName }
            saveDmChannels(list)
        }
    }

    fun cacheChannelNames(groups: List<CategoryGroup>) {
        groups.forEach { g ->
            g.channels.forEach { ch ->
                channelNameCache[ch.id] = ch.name
                channelCache[ch.id] = ch
            }
        }
    }

    /** Returns the highest-position coloured role for a user, or null if none. */
    suspend fun getTopRoleForUser(guildId: String, userId: String): GuildRole? {
        val cacheKey = "$guildId/$userId"
        val roleIds = memberRolesCache.getOrPut(cacheKey) {
            rest.getGuildMemberRoles(guildId, userId).getOrNull() ?: return null
        }
        val roles = guildRolesCache.getOrPut(guildId) {
            rest.getGuildRoles(guildId).getOrNull() ?: return null
        }
        val roleMap = roles.associateBy { it.id }
        // Highest-position role with a non-zero color wins — Discord's own rule
        return roleIds
            .mapNotNull { roleMap[it] }
            .filter { it.color != 0 || it.unicodeEmoji != null || it.iconHash != null }
            .maxByOrNull { it.position }
    }

    @Deprecated("Use getTopRoleForUser instead")
    suspend fun getRoleColorForUser(guildId: String, userId: String): Int? =
        getTopRoleForUser(guildId, userId)?.color

    suspend fun getGuildEmojis(guildId: String): List<GuildEmoji> {
        emojiCache[guildId]?.let { return it }
        rest.getGuildEmojis(guildId).onSuccess { list ->
            emojiCache[guildId] = list
        }
        return emojiCache[guildId] ?: emptyList()
    }

    suspend fun getGuildStickers(guildId: String): List<StickerItem> {
        stickerCache[guildId]?.let { return it }
        rest.getGuildStickers(guildId).onSuccess { list ->
            val displayable = list.filter { it.isDisplayable }
            stickerCache[guildId] = displayable
            return displayable
        }
        return emptyList()
    }

    fun getCachedChannels(guildId: String): List<CategoryGroup>? = runCatching {
        val json = prefs?.getString("channels_v2_$guildId", null) ?: return null
        val arr = JSONArray(json)
        val allChannels = Channel.listFromJson(arr)

        // Populate in-memory caches
        allChannels.forEach { ch ->
            channelCache[ch.id] = ch
            channelNameCache[ch.id] = ch.displayName
            channelGuildCache[ch.id] = guildId
        }

        val textChannels = allChannels.filter { it.isText }
        val categories = allChannels.filter { it.isCategory }.sortedBy { it.position }
        val byParent = textChannels.groupBy { it.parentId }
        val groups = mutableListOf<CategoryGroup>()
        val topLevel = byParent[null].orEmpty()
            .filter { it.hasAccess }.sortedBy { it.position }
        if (topLevel.isNotEmpty()) groups.add(CategoryGroup(null, topLevel))
        for (cat in categories) {
            val children = byParent[cat.id].orEmpty()
                .filter { it.hasAccess }.sortedBy { it.position }
            if (children.isNotEmpty()) groups.add(CategoryGroup(cat, children))
        }
        groups.ifEmpty { null }
    }.getOrNull()

    fun saveChannels(guildId: String, groups: List<CategoryGroup>) = runCatching {
        val allChannels = groups.flatMap { g -> listOfNotNull(g.category) + g.channels }
        prefs?.edit()?.putString("channels_v2_$guildId", JSONArray(allChannels.map { it.toJson() }).toString())?.apply()
    }

    private val loadedChannels = mutableSetOf<String>()

    fun markChannelRead(channelId: String, messageId: String) {
        val existing = _readState.value[channelId]
        if (existing != null && messageId <= existing.lastMessageId) return
        _readState.update { current ->
            current + (channelId to ChannelUnreadState(lastMessageId = messageId, mentionCount = 0))
        }
        applyLocalRead(channelId)
        scope.launch { rest.ackChannel(channelId, messageId) }
    }

    // Keep home badges/cards in sync after the unread state changes:
    // recompute total mentions and drop mention cards for the read channel
    private fun applyLocalRead(channelId: String) {
        _totalMentions.value = _readState.value.values.sumOf { it.mentionCount }
        _pings.update { pings -> pings.filter { it.message.channelId != channelId } }
    }

    suspend fun loadMessages(channelId: String) {
        if (mock) {
            // Simulate reading: clear the channel's unread state locally
            _readState.update { current ->
                current[channelId]?.let { current + (channelId to it.copy(mentionCount = 0)) } ?: current
            }
            applyLocalRead(channelId)
            loadedChannels.add(channelId)
            return
        }
        // Fetch channel metadata if not cached
        if (!channelCache.containsKey(channelId)) {
            rest.getChannel(channelId).onSuccess { ch ->
                channelCache[channelId] = ch
                channelNameCache[channelId] = ch.displayName  // Use displayName for DMs
                ch.guildId?.let { guildId ->
                    channelGuildCache[channelId] = guildId
                }
            }
        }

        rest.getMessages(channelId).onSuccess { fetched ->
            val fetchedList = fetched.reversed()
            fetchedList.forEach { userDisplayNames[it.author.id] = it.author.displayName }
            _messages.update { current ->
                val existing = current[channelId].orEmpty()
                val lastFetchedId = fetchedList.lastOrNull()?.id ?: ""
                val newOnly = existing.filter { it.id > lastFetchedId }
                current + (channelId to (fetchedList + newOnly))
            }
            loadedChannels.add(channelId)
            fetchedList.lastOrNull()?.id?.let { markChannelRead(channelId, it) }
        }
    }

    fun getDisplayName(userId: String): String? = userDisplayNames[userId]
    fun isChannelLoaded(channelId: String) = channelId in loadedChannels

    suspend fun sendMessage(channelId: String, content: String): Result<DiscordMessage> {
        val result = rest.sendMessage(channelId, content)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun sendGifAttachment(channelId: String, gifUrl: String): Result<DiscordMessage> {
        val result = rest.sendGifAttachment(channelId, gifUrl)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun sendFileAttachment(
        channelId: String,
        fileBytes: ByteArray,
        filename: String,
        mimeType: String,
        caption: String = ""
    ): Result<DiscordMessage> {
        val result = rest.sendFileAttachment(channelId, fileBytes, filename, mimeType, caption)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun sendVoiceMessage(
        channelId: String,
        audioBytes: ByteArray,
        durationSecs: Double
    ): Result<DiscordMessage> {
        val result = rest.sendVoiceMessage(channelId, audioBytes, durationSecs)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun sendSticker(channelId: String, stickerId: String): Result<DiscordMessage> {
        val result = rest.sendSticker(channelId, stickerId)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun sendReply(channelId: String, content: String, replyToId: String): Result<DiscordMessage> {
        val result = rest.sendReply(channelId, content, replyToId)
        result.onSuccess { msg ->
            lastSentAt[channelId] = System.currentTimeMillis()
            _messages.update { current ->
                val list = current[channelId].orEmpty().toMutableList()
                if (list.none { it.id == msg.id }) list.add(msg)
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun editMessage(channelId: String, messageId: String, newContent: String): Result<DiscordMessage> {
        val result = rest.editMessage(channelId, messageId, newContent)
        result.onSuccess { updated ->
            _messages.update { current ->
                val list = current[channelId]?.map { if (it.id == updated.id) updated else it }
                    ?: return@update current
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun deleteMessage(channelId: String, messageId: String): Result<Unit> {
        val result = rest.deleteMessage(channelId, messageId)
        result.onSuccess {
            _messages.update { current ->
                val list = current[channelId]?.filter { it.id != messageId }
                    ?: return@update current
                current + (channelId to list)
            }
        }
        return result
    }

    suspend fun fetchUserProfile(userId: String): Result<DiscordUser> =
        rest.getUserProfile(userId)

    suspend fun openDmWithUser(userId: String): Result<Channel> =
        rest.createDmChannel(userId)

    suspend fun toggleReaction(channelId: String, messageId: String, emoji: ReactionEmoji) {
        val msg = _messages.value[channelId]?.firstOrNull { it.id == messageId } ?: return
        val existing = msg.reactions.firstOrNull { it.emoji.apiKey == emoji.apiKey }
        if (existing?.me == true) {
            rest.removeReaction(channelId, messageId, emoji.apiKey)
            updateReactionLocally(channelId, messageId, emoji, delta = -1, me = false)
        } else {
            rest.addReaction(channelId, messageId, emoji.apiKey)
            updateReactionLocally(channelId, messageId, emoji, delta = +1, me = true)
        }
    }

    private fun updateReactionLocally(
        channelId: String, messageId: String,
        emoji: ReactionEmoji, delta: Int, me: Boolean?
    ) {
        _messages.update { current ->
            val list = current[channelId]?.map { msg ->
                if (msg.id != messageId) return@map msg
                val existing = msg.reactions.firstOrNull { it.emoji.apiKey == emoji.apiKey }
                val newReactions = if (existing != null) {
                    val newCount = existing.count + delta
                    val newMe = me ?: existing.me
                    if (newCount <= 0) msg.reactions.filter { it.emoji.apiKey != emoji.apiKey }
                    else msg.reactions.map {
                        if (it.emoji.apiKey == emoji.apiKey) it.copy(count = newCount, me = newMe) else it
                    }
                } else {
                    if (delta > 0) msg.reactions + Reaction(emoji, 1, me = me == true)
                    else msg.reactions
                }
                msg.copy(reactions = newReactions)
            } ?: return@update current
            current + (channelId to list)
        }
    }

    private fun observeGatewayEvents() {
        scope.launch {
            gateway.events.collect { event ->
                when (event) {
                    is GatewayEvent.Ready -> {
                        _currentUser.value = event.user
                        currentUserId = event.user.id
                        if (event.guilds.isNotEmpty()) {
                            // Merge with REST guilds (already loaded or incoming):
                            // keep existing entries on conflict, append missing ones
                            val known = _guilds.value.associateBy { it.id }
                            val merged = _guilds.value +
                                    event.guilds.filter { it.id !in known }
                            _guilds.value = merged
                            saveGuilds(merged)
                        }
                        if (event.channels.isNotEmpty()) {
                            event.channels.forEach { ch ->
                                channelCache[ch.id] = ch
                                if (ch.name.isNotBlank()) channelNameCache[ch.id] = ch.name
                                ch.guildId?.let { channelGuildCache[ch.id] = it }
                            }
                        }
                        if (event.readState.isNotEmpty()) {
                            _readState.value = event.readState
                            _totalMentions.value = event.readState.values.sumOf { it.mentionCount }
                        }
                        if (event.presences.isNotEmpty()) {
                            _presences.value = event.presences
                                .filter { it.userId.isNotEmpty() }
                                .associateBy { it.userId }
                        }
                        // Re-apply the status the user picked so it survives
                        // fresh sessions/reconnects (Discord defaults to online).
                        val storedStatus = context?.let { SetupPreferences.getSelfStatus(it) }
                        if (storedStatus != null && storedStatus != "online") {
                            gateway.updatePresence(storedStatus)
                        }
                    }

                    is GatewayEvent.MessageCreate -> {
                        val msg = event.message
                        userDisplayNames[msg.author.id] = msg.author.displayName
                        val myId = currentUserId
                        if (myId != null && msg.author.id == myId &&
                            event.guildId != null && event.memberRoleIds.isNotEmpty()
                        ) {
                            myRolesByGuild[event.guildId] = event.memberRoleIds
                        }
                        _messages.update { current ->
                            val list = current[msg.channelId]?.toMutableList() ?: mutableListOf()
                            if (list.none { it.id == msg.id }) list.add(msg)
                            current + (msg.channelId to list)
                        }
                        val isDmChannel = _dmChannels.value.any { it.id == msg.channelId }
                        if (isDmChannel) {
                            _dmChannels.update { channels ->
                                channels.map { ch ->
                                    if (ch.id == msg.channelId &&
                                        (ch.lastMessageId == null || msg.id > ch.lastMessageId)
                                    )
                                        ch.copy(lastMessageId = msg.id)
                                    else ch
                                }
                            }
                        }
                        msg.guildId?.let { channelGuildCache[msg.channelId] = it }
                        if (myId != null && msg.author.id != myId) {
                            val guildId = event.guildId ?: msg.guildId
                            val memberRoles =
                                if (guildId != null) myRolesByGuild[guildId] ?: emptyList() else emptyList()
                            if (msg.pingFor(myId, memberRoles)) {
                                val channelName = channelNameCache[msg.channelId] ?: msg.channelId
                                val guildName = msg.guildId?.let { gid ->
                                    _guilds.value.firstOrNull { it.id == gid }?.name
                                }
                                _pings.update { current ->
                                    (listOf(Ping(msg, channelName, guildName)) + current).take(5)
                                }
                            }
                            // DM messages carry no guild_id, so detection works even
                            // before the DM channel list has finished loading
                            val isDmMsg = isDmChannel || (event.guildId == null && msg.guildId == null)
                            if (isDmMsg || msg.pingFor(myId, memberRoles)) {
                                if (suppressNotificationsFor != msg.channelId) {
                                    _notifications.tryEmit(
                                        MessageNotification(
                                            channelId = msg.channelId,
                                            channelName = channelNameCache[msg.channelId],
                                            guildId = event.guildId ?: msg.guildId,
                                            guildName = msg.guildId?.let { gid ->
                                                _guilds.value.firstOrNull { it.id == gid }?.name
                                            },
                                            authorName = msg.author.displayName,
                                            content = msg.content,
                                            isDm = isDmMsg
                                        )
                                    )
                                }
                            }
                        }
                        _typing.update { current ->
                            val users = current[msg.channelId].orEmpty() - msg.author.id
                            if (users.isEmpty()) current - msg.channelId
                            else current + (msg.channelId to users)
                        }
                        val typingKey = "${msg.channelId}:${msg.author.id}"
                        typingJobs[typingKey]?.cancel()
                        typingJobs.remove(typingKey)
                    }

                    is GatewayEvent.MessageUpdate -> {
                        val updated = event.message
                        _messages.update { current ->
                            val list = current[updated.channelId]?.map {
                                if (it.id == updated.id) updated else it
                            } ?: return@update current
                            current + (updated.channelId to list)
                        }
                    }

                    is GatewayEvent.MessageDelete -> {
                        _messages.update { current ->
                            val list = current[event.channelId]?.filter { it.id != event.id }
                                ?: return@update current
                            current + (event.channelId to list)
                        }
                    }

                    is GatewayEvent.ReactionAdd -> {
                        val isMe = event.userId == currentUserId
                        updateReactionLocally(
                            event.channelId,
                            event.messageId,
                            event.emoji,
                            +1,
                            if (isMe) true else null
                        )
                    }

                    is GatewayEvent.ReactionRemove -> {
                        val isMe = event.userId == currentUserId
                        updateReactionLocally(
                            event.channelId,
                            event.messageId,
                            event.emoji,
                            -1,
                            if (isMe) false else null
                        )
                    }

                    is GatewayEvent.TypingStart -> {
                        event.displayName?.let { userDisplayNames[event.userId] = it }
                        val updated = _typing.value.toMutableMap()
                        val users = (updated[event.channelId] ?: emptySet()) + event.userId
                        updated[event.channelId] = users
                        _typing.value = updated.toMap()
                        val key = "${event.channelId}:${event.userId}"
                        typingJobs[key]?.cancel()
                        typingJobs[key] = scope.launch {
                            delay(10_000)
                            _typing.update { current ->
                                val users = current[event.channelId].orEmpty() - event.userId
                                if (users.isEmpty()) current - event.channelId
                                else current + (event.channelId to users)
                            }
                            typingJobs.remove(key)
                        }
                    }

                    is GatewayEvent.PresenceUpdate -> {
                        val p = event.presence
                        if (p.userId.isNotEmpty()) {
                            _presences.update { current -> current + (p.userId to p) }
                        }
                    }

                    is GatewayEvent.Unknown -> {}
                }
            }
        }
    }

    // Debug-only: fills the state with fake data so the app can be exercised
    // without logging in. Enabled via `adb shell am start ... --ez mock true`.
    private fun seedMockData() {
        val me = DiscordUser(id = "1001", username = "watchtester", discriminator = "0001", globalName = "Watch Tester", avatarHash = null)
        val alice = DiscordUser(id = "2001", username = "alice", discriminator = "0002", globalName = "Alice", avatarHash = null)
        val bob = DiscordUser(id = "2002", username = "bob", discriminator = "0003", globalName = "Bob", avatarHash = null)
        val carol = DiscordUser(id = "2003", username = "carol", discriminator = "0004", globalName = "Carol", avatarHash = null)
        val dave = DiscordUser(id = "2004", username = "dave", discriminator = "0005", globalName = "Dave", avatarHash = null)

        _currentUser.value = me
        currentUserId = me.id
        userDisplayNames[me.id] = me.displayName
        userDisplayNames[alice.id] = alice.displayName
        userDisplayNames[bob.id] = bob.displayName
        userDisplayNames[carol.id] = carol.displayName
        userDisplayNames[dave.id] = dave.displayName

        _guilds.value = listOf(
            Guild("9001", "Wear OS Dev", null),
            Guild("9002", "Gaming Lounge", null),
            Guild("9003", "Discord Testers", null)
        )

        val dmAlice = Channel("3001", ChannelType.DM, null, "", null, "6009", null, 0, recipients = listOf(alice))
        val dmBob = Channel("3002", ChannelType.DM, null, "", null, "6003", null, 0, recipients = listOf(bob))
        val dmCarol = Channel("3003", ChannelType.DM, null, "", null, "6008", null, 0, recipients = listOf(carol))
        val dmDave = Channel("3004", ChannelType.DM, null, "", null, "6014", null, 0, recipients = listOf(dave))
        _dmChannels.value = listOf(dmAlice, dmBob, dmCarol, dmDave)

        val general = Channel("4001", ChannelType.GUILD_TEXT, "9001", "general", "Watch talk", "6010", null, 0)
        val development = Channel("4002", ChannelType.GUILD_TEXT, "9001", "development", "Build logs", "6007", null, 1)
        val bugReports = Channel("4005", ChannelType.GUILD_TEXT, "9001", "bug-reports", null, "6011", null, 2)
        val help = Channel("4006", ChannelType.GUILD_TEXT, "9001", "help", null, "6012", null, 3)
        val lounge = Channel("4003", ChannelType.GUILD_TEXT, "9002", "lounge", null, "6004", null, 0)
        val memes = Channel("4004", ChannelType.GUILD_TEXT, "9002", "memes", null, "6005", null, 1)

        val all = listOf(general, development, bugReports, help, lounge, memes)

        val t = { m: Int -> "2026-09-21T09:0$m:00.000+00:00" }
        fun msg(id: String, ch: String, author: DiscordUser, content: String, mentionMe: Boolean = false, everyone: Boolean = false) =
            DiscordMessage(
                id = id, channelId = ch, author = author, content = content, timestamp = t(1),
                editedTimestamp = null,
                mentionedUsers = if (mentionMe) listOf(me) else emptyList(),
                mentionedUserIds = if (mentionMe) listOf(me.id) else emptyList(),
                mentionEveryone = everyone,
                guildId = all.firstOrNull { it.id == ch }?.guildId
            )

        _messages.value = mapOf(
            "3001" to listOf(
                msg("6001", "3001", alice, "Hey! how is the watch beta going?"),
                msg("6002", "3001", me, "just shipped the battery fix"),
                msg("6009", "3001", alice, "<@1001> can you check the update notification?", mentionMe = true)
            ),
            "3002" to listOf(msg("6003", "3002", bob, "gg on the release")),
            "3003" to listOf(msg("6008", "3003", carol, "typing test")),
            "3004" to listOf(msg("6014", "3004", dave, "brb, walking the dog")),
            "4001" to listOf(
                msg("6005", "4001", bob, "morning all"),
                msg("6006", "4001", carol, "who broke the build?"),
                msg("6007", "4001", alice, "not me"),
                msg("6010", "4001", bob, "@everyone release time!", everyone = true)
            ),
            "4002" to listOf(msg("6004", "4002", me, "pushed the notification changes")),
            "4005" to listOf(msg("6011", "4005", carol, "<@1001> the list overflow is fixed", mentionMe = true)),
            "4006" to listOf(msg("6012", "4006", alice, "<@1001> welcome to the help channel", mentionMe = true)),
            "4004" to listOf(msg("6013", "4004", bob, "<@1001> meme of the day", mentionMe = true))
        )

        _presences.value = mapOf(
            "2001" to UserPresence("2001", OnlineStatus.ONLINE),
            "2002" to UserPresence("2002", OnlineStatus.DND),
            "2003" to UserPresence("2003", OnlineStatus.OFFLINE),
            "2004" to UserPresence("2004", OnlineStatus.IDLE)
        )

        _readState.value = mapOf(
            "4001" to ChannelUnreadState("6010", mentionCount = 1),
            "3001" to ChannelUnreadState("6009", mentionCount = 1),
            "4005" to ChannelUnreadState("6011", mentionCount = 3),
            "4006" to ChannelUnreadState("6012", mentionCount = 2),
            "4004" to ChannelUnreadState("6013", mentionCount = 1)
        )
        _totalMentions.value = 8

        _pings.value = listOf(
            Ping(msg("6010", "4001", bob, "@everyone release time!", everyone = true), "general", "Wear OS Dev")
        )

        all.forEach { ch ->
            channelCache[ch.id] = ch
            channelNameCache[ch.id] = ch.displayName
        }
        _dmChannels.value.forEach { ch ->
            channelNameCache[ch.id] = ch.displayName
            channelCache[ch.id] = ch
        }
        channelGuildCache["4001"] = "9001"
        channelGuildCache["4002"] = "9001"
        channelGuildCache["4005"] = "9001"
        channelGuildCache["4006"] = "9001"
        channelGuildCache["4003"] = "9002"
        channelGuildCache["4004"] = "9002"
        loadedChannels.addAll(all.map { it.id })
        loadedChannels.addAll(listOf("3001", "3002", "3003"))

        // Cache guild channels so ServerChannelsScreen shows them offline
        val groups = listOf(
            CategoryGroup(null, listOf(general, development, bugReports, help))
        )
        saveChannels("9001", groups)
        saveChannels("9002", listOf(CategoryGroup(null, listOf(lounge, memes))))
    }

    private fun loadCachedGuilds(): List<Guild> = runCatching {
        val json = prefs?.getString("guilds", null) ?: return emptyList()
        val arr = JSONArray(json)
        (0 until arr.length()).map { Guild.fromJson(arr.getJSONObject(it)) }
    }.getOrElse { emptyList() }

    private fun saveGuilds(list: List<Guild>) = runCatching {
        prefs?.edit()?.putString("guilds", JSONArray(list.map { it.toJson() }).toString())?.apply()
    }

    private fun loadCachedDmChannels(): List<Channel> = runCatching {
        val json = prefs?.getString("dm_channels", null) ?: return emptyList()
        val channels = Channel.listFromJson(JSONArray(json))
        // Populate in-memory cache
        channels.forEach { ch ->
            channelNameCache[ch.id] = ch.displayName
            channelCache[ch.id] = ch
        }
        channels
    }.getOrElse { emptyList() }

    private fun saveDmChannels(list: List<Channel>) = runCatching {
        prefs?.edit()?.putString("dm_channels", JSONArray(list.map { it.toJson() }).toString())?.apply()
    }
}
