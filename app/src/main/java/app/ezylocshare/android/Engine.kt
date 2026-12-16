package app.ezylocshare.android

import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class Member(
    val id: String,
    var name: String = "",
    var lat: Double? = null,
    var lng: Double? = null,
    var accuracy: Float? = null,
    var speed: Float? = null,
    var updatedAt: Long = 0L,
    @Volatile var presenceUpdatedAt: Long = 0L,
    var online: Boolean = false,
    var sharing: Boolean = false,
    /** Their device key; decrypts their payloads. */
    @Volatile var deviceKey: ByteArray? = null,
    @Volatile var encrypted: Boolean = false,
)

/** A person we subscribe to (and who subscribed back). */
data class Contact(
    val id: String,
    var name: String,
    var deviceKeyB64: String,
    var publicKeyB64: String? = null,
)

/**
 * App-wide state + MQTT connection management.
 *
 * Simple subscribe-each-other model (no circles): each device publishes
 * AES-256-GCM encrypted location/presence to devices/{memberId}/… under
 * its own device key. People exchange device keys by scanning each
 * other's QR code (or share link); scanning someone adds them to your
 * contacts and sends them a subscribe request (X25519-encrypted) so
 * they can add you back. Only contacts hold your device key, so only
 * they can decrypt your location.
 */
object Engine {
    private fun t(en: String, my: String): String =
        if (try { prefs.getString("lang", "my") } catch (_: Exception) { "my" } == "en") en else my

    const val DEFAULT_HOST = ""
    const val DEFAULT_PORT = 8883

    private lateinit var prefs: SharedPreferences

    var memberId: String = ""
        private set
    var myName: String
        get() = prefs.getString("name", "Me") ?: "Me"
        set(v) {
            prefs.edit().putString("name", v).apply()
            publishPresence()
            publishLastLocation(force = true)
        }

    val contacts = CopyOnWriteArrayList<Contact>()
    val hasContacts: Boolean get() = contacts.isNotEmpty()
    fun isContact(id: String): Boolean = contacts.any { it.id == id }

    // One-time invite tokens: each My-code QR/link carries a fresh token,
    // valid once. The device key is NOT in the code any more; it is sent
    // back only after the token checks out, so a reused/screenshot code
    // gives a second person nothing.
    private fun loadTokens(): JSONObject = try {
        JSONObject(prefs.getString("inviteTokens", "{}") ?: "{}")
    } catch (_: Exception) { JSONObject() }

    private fun saveTokens(o: JSONObject) {
        prefs.edit().putString("inviteTokens", o.toString()).apply()
    }

    private fun newInviteToken(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        val o = loadTokens()
        val now = System.currentTimeMillis()
        val expired = o.keys().asSequence().filter { o.optLong(it) < now }.toList()
        expired.forEach { o.remove(it) }
        o.put(token, now + 7L * 24 * 3600 * 1000)
        saveTokens(o)
        return token
    }

    /** True (and burns the token) if it is a live one-time token. */
    fun burnInviteToken(token: String): Boolean {
        if (token.isEmpty()) return false
        val o = loadTokens()
        val expiry = o.optLong(token, 0L)
        if (expiry == 0L) return false
        o.remove(token)
        saveTokens(o)
        return expiry >= System.currentTimeMillis()
    }

    // People we added by code and are waiting for their key back.
    fun addPending(id: String) {
        val set = prefs.getStringSet("pendingAdds", emptySet())!!.toMutableSet()
        set.add(id)
        prefs.edit().putStringSet("pendingAdds", set).apply()
    }

    fun isPending(id: String): Boolean =
        prefs.getStringSet("pendingAdds", emptySet())!!.contains(id)

    private fun clearPending(id: String) {
        val set = prefs.getStringSet("pendingAdds", emptySet())!!.toMutableSet()
        if (set.remove(id)) prefs.edit().putStringSet("pendingAdds", set).apply()
        val nonces = loadPendingNonces()
        if (nonces.has(id)) {
            nonces.remove(id)
            savePendingNonces(nonces)
        }
    }

    private fun loadPendingNonces(): JSONObject = try {
        JSONObject(prefs.getString("pendingNonces", "{}") ?: "{}")
    } catch (_: Exception) { JSONObject() }

    private fun savePendingNonces(o: JSONObject) {
        prefs.edit().putString("pendingNonces", o.toString()).apply()
    }

    private fun newPendingNonce(targetId: String): String {
        val nonce = Crypto.randomHex(16)
        val o = loadPendingNonces()
        o.put(targetId, nonce)
        savePendingNonces(o)
        return nonce
    }

    private fun consumePendingNonce(targetId: String, nonce: String): Boolean {
        if (nonce.isEmpty()) return false
        val o = loadPendingNonces()
        val expected = o.optString(targetId, "")
        if (expected.isEmpty() || expected != nonce) return false
        o.remove(targetId)
        savePendingNonces(o)
        return true
    }

    var brokerHost: String
        get() = prefs.getString("brokerHost", DEFAULT_HOST) ?: DEFAULT_HOST
        private set(v) { prefs.edit().putString("brokerHost", v).apply() }
    var brokerPort: Int
        get() = prefs.getInt("brokerPort", DEFAULT_PORT)
        private set(v) { prefs.edit().putInt("brokerPort", v).apply() }
    var brokerTls: Boolean
        get() = prefs.getBoolean("brokerTls", false)
        private set(v) { prefs.edit().putBoolean("brokerTls", v).apply() }

    private fun useTlsFor(host: String, port: Int): Boolean =
        port == 8883 || (host == brokerHost && brokerTls)
    var sharing: Boolean
        get() = prefs.getBoolean("sharing", true)
        set(v) { prefs.edit().putBoolean("sharing", v).apply() }

    lateinit var deviceKey: ByteArray
        private set
    private var invitePrivateKeyB64: String? = null
    private var invitePublicKeyB64: String? = null

    val members = ConcurrentHashMap<String, Member>()
    @Volatile var myLocation: Location? = null
        private set
    @Volatile var connected: Boolean = false
        private set
    @Volatile var statusText: String = "Not connected"
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyListeners() { listeners.forEach { try { it() } catch (_: Exception) {} } }

    /** Someone scanned our QR and wants to share locations with us. */
    /** Someone removed us: their name is gone from our list too. */
    @Volatile var onPersonRemoved: ((name: String) -> Unit)? = null

    @Volatile var onSubscribeRequest:
        ((fromId: String, fromName: String, deviceKeyB64: String,
          publicKeyB64: String?, host: String, port: Int,
          needsApproval: Boolean, replyNonce: String) -> Unit)? = null

    /** Someone we added declined our request. */
    @Volatile var onRequestDeclined: ((name: String) -> Unit)? = null

    @Volatile private var uiActive = false
    @Volatile private var client: MqttClient? = null
    @Volatile private var loopRunning = false
    @Volatile private var lastPublishAt = 0L
    @Volatile private var lastPublishedLoc: Location? = null
    private val subscribedDevices = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("location_circle", Context.MODE_PRIVATE)
        var id = prefs.getString("memberId", null)
        if (id == null) {
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 16)
            prefs.edit().putString("memberId", id).apply()
        }
        memberId = id
        var dk = prefs.getString("deviceKey", null)?.let { Crypto.unb64(it) }
        if (dk == null || dk.size != 32) {
            dk = Crypto.generateKey()
            prefs.edit().putString("deviceKey", Crypto.b64(dk)).apply()
        }
        deviceKey = dk
        invitePrivateKeyB64 = prefs.getString("invitePrivateKey", null)
        invitePublicKeyB64 = prefs.getString("invitePublicKey", null)
        if (invitePrivateKeyB64 == null) {
            Crypto.generateInviteKeyPair()?.let { (priv, pub) ->
                invitePrivateKeyB64 = priv
                invitePublicKeyB64 = pub
                prefs.edit()
                    .putString("invitePrivateKey", priv)
                    .putString("invitePublicKey", pub)
                    .apply()
            }
        }
        loadContacts()
        ensureSelfMember()
    }

    private fun loadContacts() {
        contacts.clear()
        val raw = prefs.getString("contacts", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                contacts.add(Contact(
                    o.getString("id"),
                    o.optString("name", "Person"),
                    o.getString("deviceKey"),
                    o.optString("pub").ifEmpty { null },
                ))
            }
        } catch (_: Exception) {}
        for (c in contacts) {
            val m = members.getOrPut(c.id) { Member(c.id) }
            m.name = c.name
            m.deviceKey = Crypto.unb64(c.deviceKeyB64)
            m.encrypted = true
        }
    }

    private fun saveContacts() {
        val arr = JSONArray()
        for (c in contacts) {
            val o = JSONObject()
                .put("id", c.id).put("name", c.name)
                .put("deviceKey", c.deviceKeyB64)
            c.publicKeyB64?.let { o.put("pub", it) }
            arr.put(o)
        }
        prefs.edit().putString("contacts", arr.toString()).apply()
    }

    private fun ensureSelfMember() {
        val me = members.getOrPut(memberId) { Member(memberId) }
        me.name = myName
        me.online = connected
        me.sharing = sharing
        me.deviceKey = deviceKey
        me.encrypted = true
    }

    fun setUiActive(active: Boolean) {
        uiActive = active
        if (active) startLoop() else maybeStopLoop()
    }

    fun onSharingChanged() {
        ensureSelfMember()
        if (sharing) startLoop() else { publishPresence(); maybeStopLoop() }
        notifyListeners()
    }

    private fun desiredConnected() = uiActive || sharing

    @Synchronized
    private fun startLoop() {
        if (loopRunning) return
        loopRunning = true
        Thread({ connectionLoop() }, "mqtt-loop").apply { isDaemon = true }.start()
    }

    private fun maybeStopLoop() {
        if (!desiredConnected()) {
            try { client?.disconnect(graceful = true) } catch (_: Exception) {}
        }
    }

    fun reconnect() {
        try { client?.disconnect(graceful = true) } catch (_: Exception) {}
        startLoop()
    }

    private fun presencePlain(online: Boolean): JSONObject {
        return JSONObject()
            .put("id", memberId)
            .put("name", myName)
            .put("online", online)
            .put("sharing", sharing && online)
            .put("ts", System.currentTimeMillis())
    }

    private fun presenceJson(online: Boolean): ByteArray {
        return Crypto.encryptJson(deviceKey, presencePlain(online))
            .toString().toByteArray(Charsets.UTF_8)
    }

    private fun connectionLoop() {
        var backoffMs = 2_000L
        while (desiredConnected()) {
            if (brokerHost.isBlank()) {
                connected = false
                statusText = t("No server set — open ☰ → Configure → Server", "ဆာဗာ မသတ်မှတ်ရသေးပါ — ☰ → ဆက်တင်များ → ဆာဗာ ကို ဖွင့်ပါ")
                notifyListeners()
                try { Thread.sleep(2_000) } catch (_: InterruptedException) {}
                continue
            }
            try {
                statusText = t("Connecting to $brokerHost:$brokerPort…", "$brokerHost:$brokerPort သို့ ချိတ်ဆက်နေသည်…")
                notifyListeners()
                subscribedDevices.clear()
                val c = MqttClient(
                    host = brokerHost,
                    port = brokerPort,
                    clientId = "lc-${memberId.take(8)}-${Crypto.randomHex(8)}",
                    willTopic = "devices/$memberId/presence",
                    willPayload = presenceJson(false),
                    onMessage = { topic, payload -> handleMessage(topic, payload) },
                    onDisconnected = { reason ->
                        connected = false
                        statusText = t("Disconnected ($reason)", "ချိတ်ဆက်မှု ပြတ်သွားသည် ($reason)")
                        ensureSelfMember()
                        notifyListeners()
                    },
                    useTls = useTlsFor(brokerHost, brokerPort),
                )
                client = c
                if (!c.connect()) {
                    statusText = t("Broker refused connection", "ဆာဗာက ချိတ်ဆက်မှုကို ငြင်းပယ်သည်")
                    notifyListeners()
                    throw IllegalStateException("connack refused")
                }
                connected = true
                backoffMs = 2_000L
                statusText = t("Connected", "ချိတ်ဆက်ထားသည်")
                Log.i("EzyLocShare", "Engine connected memberId=${memberId.take(8)} contacts=${contacts.size} broker=$brokerHost:$brokerPort")
                c.subscribe("invites/$memberId/+")
                for (contact in contacts) subscribeDevice(c, contact.id)
                subscribeDevice(c, memberId)
                publishPresence()
                publishLastLocation(force = true)
                ensureSelfMember()
                notifyListeners()

                var ticks = 0
                while (desiredConnected() && c.connected) {
                    Thread.sleep(500)
                    // Self-heal subscriptions: a subscribe sent on a stale
                    // connection is lost silently, and a newly added
                    // person would stay invisible until restart. Re-sending
                    // every 10s replays retained location/presence.
                    if (++ticks % 20 == 0) resubscribeAll()
                    // Re-publish last known location at least every 15s even
                    // when stationary/indoors so contacts see fresh updates.
                    if (sharing && myLocation != null &&
                        System.currentTimeMillis() - lastPublishAt >= 15_000L) {
                        publishLastLocation()
                    }
                }
                if (!desiredConnected()) {
                    publishPresence(forceOffline = true)
                    Thread.sleep(150)
                    c.disconnect(graceful = true)
                }
            } catch (e: Exception) {
                Log.w("EzyLocShare", "Engine connectionLoop error: ${e.javaClass.simpleName}: ${e.message}")
                connected = false
                if (desiredConnected()) {
                    statusText = t("Cannot reach broker — retrying…", "ဆာဗာသို့ မရောက်နိုင်ပါ — ထပ်ကြိုးစားနေသည်…")
                    notifyListeners()
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) {}
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }
            }
        }
        connected = false
        statusText = t("Not connected", "မချိတ်ဆက်ထားပါ")
        loopRunning = false
        ensureSelfMember()
        notifyListeners()
    }

    /** Re-send all contact subscriptions (heals a subscribe lost on a stale connection). */
    fun resubscribeAll() {
        val c = client ?: return
        if (!c.connected) return
        subscribedDevices.clear()
        for (contact in contacts) subscribeDevice(c, contact.id)
    }

    private fun subscribeDevice(c: MqttClient, mid: String) {
        if (!subscribedDevices.add(mid)) return
        try {
            c.subscribe("devices/$mid/location")
            c.subscribe("devices/$mid/presence")
        } catch (_: Exception) {
            subscribedDevices.remove(mid)
        }
    }

    private fun handleMessage(topic: String, payload: ByteArray) {
        try {
            val text = String(payload, Charsets.UTF_8)
            Log.d("EzyLocShare", "MQTT RX topic=$topic len=${payload.size}")
            if (topic.startsWith("invites/$memberId/")) {
                if (text.isBlank()) return
                var o = JSONObject(text)
                // Require X25519 encryption on all invite/control messages when we have a keypair.
                if (o.optString("type") == "kzn-invite-enc") {
                    val priv = invitePrivateKeyB64 ?: return
                    val dec = Crypto.decryptInvite(priv, o)
                    if (dec == null) {
                        Log.w("EzyLocShare", "Invite decryptInvite failed on $topic")
                        return
                    }
                    o = dec
                } else if (invitePrivateKeyB64 != null) {
                    Log.w("EzyLocShare", "Invite rejected unencrypted type=${o.optString("type")} on $topic")
                    return
                }
                // Control messages from existing contacts (removed / key-update) must also
                // be authenticated with the sender's current deviceKey.
                if (o.optString("auth") == "device-key" && Crypto.isEnvelope(o)) {
                    val claimedFrom = o.optString("fromId")
                    val contact = contacts.firstOrNull { it.id == claimedFrom } ?: run {
                        if (claimedFrom.isNotEmpty()) clearInvite(claimedFrom)
                        return
                    }
                    val senderKey = Crypto.unb64(contact.deviceKeyB64) ?: return
                    val inner = Crypto.decryptJson(senderKey, o) ?: return
                    if (inner.optString("fromId") != claimedFrom) return
                    when (inner.optString("type")) {
                        "removed" -> {
                            contacts.remove(contact)
                            saveContacts()
                            members.remove(claimedFrom)
                            subscribedDevices.remove(claimedFrom)
                            clearInvite(claimedFrom)
                            notifyListeners()
                            onPersonRemoved?.invoke(contact.name)
                        }
                        "key-update" -> {
                            val newKey = inner.optString("deviceKey").ifEmpty { return }
                            contact.deviceKeyB64 = newKey
                            saveContacts()
                            members[claimedFrom]?.deviceKey = Crypto.unb64(newKey)
                            clearInvite(claimedFrom)
                            notifyListeners()
                        }
                    }
                    return
                }
                when (o.optString("type")) {
                    "subscribe" -> {
                        val fromId = o.optString("fromId")
                        if (fromId.isEmpty() || fromId == memberId) return
                        val token = o.optString("token")
                        val nonce = o.optString("nonce")
                        if (token.isNotEmpty()) {
                            if (!burnInviteToken(token)) {
                                clearInvite(fromId)
                                return
                            }
                            if (isContact(fromId)) {
                                addContact(
                                    fromId, o.optString("fromName", "Person"),
                                    o.optString("deviceKey"),
                                    o.optString("pub").ifEmpty { null },
                                )
                                clearInvite(fromId)
                            } else {
                                onSubscribeRequest?.invoke(
                                    fromId,
                                    o.optString("fromName", "Someone"),
                                    o.optString("deviceKey"),
                                    o.optString("pub").ifEmpty { null },
                                    o.optString("host", DEFAULT_HOST),
                                    o.optInt("port", DEFAULT_PORT),
                                    true,
                                    nonce,
                                )
                            }
                        } else {
                            // Reply to our own add: must be pending AND carry our matching reply nonce.
                            if (!isPending(fromId) || !consumePendingNonce(fromId, nonce)) {
                                clearInvite(fromId)
                                return
                            }
                            onSubscribeRequest?.invoke(
                                fromId,
                                o.optString("fromName", "Someone"),
                                o.optString("deviceKey"),
                                o.optString("pub").ifEmpty { null },
                                o.optString("host", DEFAULT_HOST),
                                o.optInt("port", DEFAULT_PORT),
                                false,
                                "",
                            )
                        }
                    }
                    "declined" -> {
                        val fromId = o.optString("fromId")
                        val nonce = o.optString("nonce")
                        if (isPending(fromId) && consumePendingNonce(fromId, nonce)) {
                            clearPending(fromId)
                            clearInvite(fromId)
                            onRequestDeclined?.invoke(
                                o.optString("fromName", "Someone"))
                        } else {
                            clearInvite(fromId)
                        }
                    }
                }
                return
            }
            val parts = topic.split("/")
            if (parts.size == 3 && parts[0] == "devices") {
                val member = members[parts[1]]
                if (member == null) {
                    Log.w("EzyLocShare", "RX for unknown member=${parts[1].take(8)} kind=${parts[2]}")
                    return
                }
                applyMemberMessage(member, parts[2], text)
            }
        } catch (e: Exception) {
            Log.w("EzyLocShare", "handleMessage error on $topic: ${e.message}")
        }
    }

    private fun applyMemberMessage(member: Member, kind: String, text: String) {
        if (text.isBlank()) return
        var o = JSONObject(text)
        if (!Crypto.isEnvelope(o)) {
            Log.w("EzyLocShare", "applyMemberMessage non-envelope member=${member.id.take(8)} kind=$kind")
            return
        }
        val key = member.deviceKey ?: run {
            Log.w("EzyLocShare", "applyMemberMessage missing deviceKey member=${member.id.take(8)}")
            return
        }
        o = Crypto.decryptJson(key, o) ?: run {
            Log.w("EzyLocShare", "applyMemberMessage decrypt failed member=${member.id.take(8)} kind=$kind")
            return
        }
        Log.d("EzyLocShare", "applyMemberMessage ok member=${member.id.take(8)} kind=$kind ts=${o.optLong("ts", 0L)}")
        member.encrypted = true
        val ts = o.optLong("ts", 0L)
        if (ts <= 0L) return
        when (kind) {
            "location" -> {
                if (ts < member.updatedAt && member.lat != null) return
                member.name = o.optString("name", member.name)
                member.lat = o.optDouble("lat").takeIf { !it.isNaN() }
                member.lng = o.optDouble("lng").takeIf { !it.isNaN() }
                member.accuracy = o.optDouble("acc").takeIf { !it.isNaN() }?.toFloat()
                member.speed = o.optDouble("speed").takeIf { !it.isNaN() }?.toFloat()
                member.updatedAt = ts
                // A fresh location proves they are online, even if the
                // retained presence message was missed (public brokers).
                if (System.currentTimeMillis() - ts < 60_000) {
                    member.online = true
                    member.sharing = true
                }
            }
            "presence" -> {
                if (ts < member.presenceUpdatedAt) return
                member.presenceUpdatedAt = ts
                member.name = o.optString("name", member.name)
                member.online = o.optBoolean("online", false)
                member.sharing = o.optBoolean("sharing", false)
            }
        }
        notifyListeners()
    }

    fun publishPresence(forceOffline: Boolean = false) {
        val c = client ?: return
        if (!c.connected) return
        try {
            c.publish(
                "devices/$memberId/presence",
                presenceJson(online = !forceOffline),
                qos = 1, retain = true,
            )
        } catch (_: Exception) {}
    }

    fun onLocation(loc: Location) {
        Log.d("EzyLocShare", "onLocation provider=${loc.provider} lat=${loc.latitude} lng=${loc.longitude} acc=${loc.accuracy}")
        myLocation = loc
        val me = members.getOrPut(memberId) { Member(memberId) }
        me.name = myName
        me.lat = loc.latitude
        me.lng = loc.longitude
        me.accuracy = if (loc.hasAccuracy()) loc.accuracy else null
        me.speed = if (loc.hasSpeed()) loc.speed else null
        me.updatedAt = System.currentTimeMillis()
        me.online = connected
        me.sharing = sharing
        publishLastLocation()
        notifyListeners()
    }

    private fun publishLastLocation(force: Boolean = false) {
        if (!sharing) return
        val loc = myLocation ?: return
        val c = client ?: return
        if (!c.connected) return
        val now = System.currentTimeMillis()
        if (!force) {
            val moved = lastPublishedLoc?.distanceTo(loc) ?: Float.MAX_VALUE
            if (now - lastPublishAt < 5_000 && moved < 25f) return
            if (now - lastPublishAt < 1_000) return
        }
        val plain = JSONObject()
            .put("id", memberId)
            .put("name", myName)
            .put("lat", loc.latitude)
            .put("lng", loc.longitude)
            .put("acc", if (loc.hasAccuracy()) loc.accuracy.toDouble() else JSONObject.NULL)
            .put("speed", if (loc.hasSpeed()) loc.speed.toDouble() else JSONObject.NULL)
            .put("bearing", if (loc.hasBearing()) loc.bearing.toDouble() else JSONObject.NULL)
            .put("ts", now)
        try {
            c.publish(
                "devices/$memberId/location",
                Crypto.encryptJson(deviceKey, plain).toString().toByteArray(Charsets.UTF_8),
                qos = 1, retain = true,
            )
            lastPublishAt = now
            lastPublishedLoc = Location(loc)
        } catch (e: Exception) {
            Log.w("EzyLocShare", "publishLastLocation failed: ${e.message}")
        }
    }

    // ---- Contacts ----

    fun addContact(id: String, name: String, deviceKeyB64: String, publicKeyB64: String?) {
        if (id == memberId || deviceKeyB64.isEmpty()) return
        clearPending(id)
        val existing = contacts.firstOrNull { it.id == id }
        if (existing == null) {
            contacts.add(Contact(id, name.ifBlank { "Person" }, deviceKeyB64, publicKeyB64))
        } else {
            if (name.isNotBlank()) existing.name = name
            existing.deviceKeyB64 = deviceKeyB64
            if (publicKeyB64 != null) existing.publicKeyB64 = publicKeyB64
        }
        saveContacts()
        val m = members.getOrPut(id) { Member(id) }
        m.name = name.ifBlank { m.name }
        m.deviceKey = Crypto.unb64(deviceKeyB64)
        m.encrypted = true
        // Force a fresh subscription so retained location/presence replay
        // immediately, even if a stale subscribe was recorded earlier.
        subscribedDevices.remove(id)
        client?.let {
            if (it.connected) {
                subscribeDevice(it, id)
                publishPresence()
                publishLastLocation(force = true)
            }
        }
        notifyListeners()
    }

    /**
     * Remove a person: their pin disappears, and our device key rotates
     * so they can no longer decrypt our location. Remaining contacts get
     * the new key automatically.
     */
    fun removeContact(id: String) {
        // Tell them first, so our name disappears from their list too.
        contacts.firstOrNull { it.id == id }?.let { removed ->
            val inner = JSONObject()
                .put("type", "removed")
                .put("fromId", memberId)
            val payload = Crypto.encryptJson(deviceKey, inner)
                .put("fromId", memberId)
                .put("auth", "device-key")
            sendToInviteTopic(removed.id, removed.publicKeyB64, payload)
        }
        contacts.removeAll { it.id == id }
        saveContacts()
        members.remove(id)
        subscribedDevices.remove(id)
        val oldDeviceKey = deviceKey
        deviceKey = Crypto.generateKey()
        prefs.edit().putString("deviceKey", Crypto.b64(deviceKey)).apply()
        ensureSelfMember()
        publishPresence()
        publishLastLocation(force = true)
        for (contact in contacts) sendKeyUpdate(contact, oldDeviceKey)
        reconnect()
        notifyListeners()
    }

    private fun sendKeyUpdate(contact: Contact, oldDeviceKey: ByteArray) {
        val inner = JSONObject()
            .put("type", "key-update")
            .put("fromId", memberId)
            .put("deviceKey", Crypto.b64(deviceKey))
        // Authenticate/encrypt with the OLD key: that is the key the
        // recipient still has for us. Encrypting with the new key
        // would make the update undecryptable for them.
        val payload = Crypto.encryptJson(oldDeviceKey, inner)
            .put("fromId", memberId)
            .put("auth", "device-key")
        sendToInviteTopic(contact.id, contact.publicKeyB64, payload)
    }

    /**
     * Ask someone to subscribe back: sends them our device key,
     * X25519-encrypted to their public key when their QR had one.
     */
    /**
     * Clear a handled subscribe request / key update. Requests live on
     * per-sender retained topics (invites/{me}/{from}) so several people
     * can ask at once without overwriting each other, and clearing the
     * retained copy stops an accepted/declined request replaying as a
     * dialog on every reconnect.
     */
    fun clearInvite(fromId: String) {
        val c = client ?: return
        if (!c.connected) return
        try {
            c.publish("invites/$memberId/$fromId", ByteArray(0), qos = 1, retain = true)
        } catch (_: Exception) {}
    }

    fun sendDeclined(targetId: String, targetPublicKeyB64: String?,
                     targetHost: String, targetPort: Int,
                     replyNonce: String = "") {
        val payload = JSONObject()
            .put("type", "declined")
            .put("fromId", memberId)
            .put("fromName", myName)
        if (replyNonce.isNotEmpty()) payload.put("nonce", replyNonce)
        sendToInviteTopic(targetId, targetPublicKeyB64, payload,
            targetHost, targetPort)
    }

    fun sendSubscribeRequest(
        targetId: String,
        targetPublicKeyB64: String?,
        targetHost: String = brokerHost,
        targetPort: Int = brokerPort,
        token: String = "",
        replyNonce: String = "",
    ): Boolean {
        val payload = JSONObject()
            .put("type", "subscribe")
            .put("fromId", memberId)
            .put("fromName", myName)
            .put("deviceKey", Crypto.b64(deviceKey))
            .put("host", brokerHost)
            .put("port", brokerPort)
        invitePublicKeyB64?.let { payload.put("pub", it) }
        if (token.isNotEmpty()) {
            payload.put("token", token)
            payload.put("nonce", newPendingNonce(targetId))
        } else if (replyNonce.isNotEmpty()) {
            payload.put("nonce", replyNonce)
        }
        return sendToInviteTopic(targetId, targetPublicKeyB64, payload, targetHost, targetPort)
    }

    private fun sendToInviteTopic(
        targetId: String,
        targetPublicKeyB64: String?,
        payload: JSONObject,
        targetHost: String = brokerHost,
        targetPort: Int = brokerPort,
    ): Boolean {
        // Never send invite/key payloads unencrypted.
        val pub = targetPublicKeyB64?.ifEmpty { null } ?: return false
        val enc = Crypto.encryptInvite(pub, payload) ?: return false
        val bytes = enc.toString().toByteArray(Charsets.UTF_8)
        if (targetHost == brokerHost && targetPort == brokerPort) {
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline) {
                val c = client
                if (c != null && c.connected) {
                    return try {
                        c.publish("invites/$targetId/$memberId", bytes, qos = 1, retain = true)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!desiredConnected()) break
                try { Thread.sleep(150) } catch (_: InterruptedException) { break }
            }
        }
        var ok = false
        val t = Thread {
            val tmp = MqttClient(
                host = targetHost, port = targetPort,
                clientId = "lc-invite-${Crypto.randomHex(8)}",
                willTopic = null, willPayload = null,
                onMessage = { _, _ -> }, onDisconnected = {},
                useTls = useTlsFor(targetHost, targetPort),
            )
            try {
                if (tmp.connect()) {
                    tmp.publish("invites/$targetId/$memberId", bytes, qos = 1, retain = true)
                    Thread.sleep(300)
                    ok = true
                }
            } catch (_: Exception) {
            } finally {
                tmp.disconnect(graceful = true)
            }
        }
        t.start()
        try { t.join(12_000) } catch (_: InterruptedException) {}
        return ok
    }

    fun setBroker(host: String, port: Int) {
        val trimmed = host.trim()
        brokerTls = trimmed.startsWith("ssl://") || trimmed.startsWith("mqtts://") || port == 8883
        brokerHost = trimmed
            .removePrefix("tcp://")
            .removePrefix("mqtt://")
            .removePrefix("ssl://")
            .removePrefix("mqtts://")
            .trimEnd('/')
        brokerPort = port
        reconnect()
        notifyListeners()
    }

    /**
     * Personal QR payload (v4): a fresh one-time token each time, and no
     * device key. Whoever uses it sends a request with the token; we
     * burn it, add them, and send our key back — two-way, once only.
     */
    fun personalJson(): String {
        return JSONObject()
            .put("type", "ezylocshare-member")
            .put("v", 4)
            .put("memberId", memberId)
            .put("name", myName)
            .put("token", newInviteToken())
            .put("host", brokerHost)
            .put("port", brokerPort)
            .apply { invitePublicKeyB64?.let { put("pub", it) } }
            .toString()
    }

    /** Share link with the same payload as the personal QR (treat as a password). */
    fun personalLink(): String {
        val encoded = android.util.Base64.encodeToString(
            personalJson().toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
        )
        return "ezylocshare://add?d=$encoded"
    }

    // ---- Backup / restore ----

    fun exportBackup(password: String): String {
        val contactsArr = JSONArray()
        for (c in contacts) {
            val o = JSONObject()
                .put("id", c.id).put("name", c.name)
                .put("deviceKey", c.deviceKeyB64)
            c.publicKeyB64?.let { o.put("pub", it) }
            contactsArr.put(o)
        }
        val inner = JSONObject()
            .put("memberId", memberId)
            .put("name", myName)
            .put("deviceKey", Crypto.b64(deviceKey))
            .put("contacts", contactsArr)
            .put("brokerHost", brokerHost)
            .put("brokerPort", brokerPort)
            .put("sharing", sharing)
        invitePrivateKeyB64?.let { inner.put("invitePrivateKey", it) }
        invitePublicKeyB64?.let { inner.put("invitePublicKey", it) }
        return Crypto.encryptWithPassword(password, inner).toString()
    }

    fun importBackup(text: String, password: String): Boolean {
        return try {
            val envelope = JSONObject(text.trim())
            if (envelope.optString("type") != "kzn-location-backup") return false
            val inner = Crypto.decryptWithPassword(password, envelope) ?: return false
            val restoredId = inner.optString("memberId")
            val restoredDeviceKey = Crypto.unb64(inner.optString("deviceKey"))
            if (restoredId.isEmpty() || restoredDeviceKey == null ||
                restoredDeviceKey.size != 32) return false

            val edit = prefs.edit()
            edit.putString("memberId", restoredId)
            edit.putString("name", inner.optString("name", "Me"))
            edit.putString("deviceKey", Crypto.b64(restoredDeviceKey))
            inner.optString("invitePrivateKey").ifEmpty { null }
                ?.let { edit.putString("invitePrivateKey", it) }
            inner.optString("invitePublicKey").ifEmpty { null }
                ?.let { edit.putString("invitePublicKey", it) }
            edit.putString("brokerHost", inner.optString("brokerHost", DEFAULT_HOST))
            edit.putInt("brokerPort", inner.optInt("brokerPort", DEFAULT_PORT))
            edit.putBoolean("sharing", inner.optBoolean("sharing", true))
            edit.apply()

            memberId = restoredId
            deviceKey = restoredDeviceKey
            invitePrivateKeyB64 = inner.optString("invitePrivateKey").ifEmpty { null }
            invitePublicKeyB64 = inner.optString("invitePublicKey").ifEmpty { null }
            contacts.clear()
            val arr = inner.optJSONArray("contacts") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                contacts.add(Contact(
                    o.getString("id"),
                    o.optString("name", "Person"),
                    o.getString("deviceKey"),
                    o.optString("pub").ifEmpty { null },
                ))
            }
            saveContacts()
            members.clear()
            subscribedDevices.clear()
            for (c in contacts) {
                val m = members.getOrPut(c.id) { Member(c.id) }
                m.name = c.name
                m.deviceKey = Crypto.unb64(c.deviceKeyB64)
                m.encrypted = true
            }
            ensureSelfMember()
            reconnect()
            notifyListeners()
            true
        } catch (_: Exception) {
            false
        }
    }
}
