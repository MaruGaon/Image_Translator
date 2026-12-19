package com.example.imagetranslator

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/** 사용자가 선택하는 번역 엔진 동작 모드. */
enum class TranslationMode {
    /** PC가 Bluetooth로 연결되어 있으면 PC 로컬 AI 우선, 미연결 시 모바일 오프라인 번역으로 자동 전환. */
    AUTO,
    /** PC 연결 여부와 무관하게 항상 모바일(ML Kit 온디바이스) 번역 사용. */
    MOBILE,
    /** 항상 PC 로컬 AI(Bluetooth) 번역만 사용. */
    PC,
    /** 캡처 이미지를 Bluetooth로 PC에 전송해 PC OCR + 로컬 AI 번역 수행. */
    PC_IMAGE
}

/** PC Bluetooth 브리지 연결 단계. */
enum class BridgeStage {
    IDLE,
    LISTENING,
    CONNECTED
}

/** 홈 화면 및 오버레이 UI에 표시되는 Bluetooth 브리지 상태 스냅샷. */
data class BridgeStatus(
    val stage: BridgeStage = BridgeStage.IDLE,
    val message: String = "PC와 연결되지 않았습니다.",
    val peerName: String? = null,
    val encryptionCode: String? = null,
    val savedPeerAddress: String? = null,
    val savedPeerName: String? = null
)

/** PC 응답 JSON을 디코딩한 내부 모델. */
internal data class PcTranslateResponse(
    val requestId: String,
    val ok: Boolean,
    val translatedText: String,
    val blocks: Map<Int, String>,
    val engine: String,
    val error: String?
)

/** PC 이미지 요청(`0x13`)의 응답 모델(식자 완성 비트맵 또는 좌표·번역문 목록). */
internal data class ImageTranslateResult(
    val lines: List<TranslatedLine>,
    val typesetBitmap: Bitmap? = null
)

/**
 * Android ↔ PC(`pcPython/phone_remote.py`) 간 암호화 Bluetooth 번역 세션을 관리하는 싱글톤 브리지.
 *
 * 홈 화면(`CapturePermissionActivity`)과 포그라운드 서비스(`CaptureOverlayService`)가
 * 동일한 Bluetooth 연결 상태와 번역 모드를 공유할 수 있도록 `@Singleton`으로 유지합니다.
 */
@Singleton
class BluetoothTranslationBridge private constructor(
    private val appContext: Context?,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.applicationContext, Unit)

    /** 단위 테스트용 기본 생성자. */
    internal constructor() : this(null, Unit)

    private val prefs by lazy {
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ImageTranslator-BT-Write").apply { isDaemon = true }
    }

    private val _mode = MutableStateFlow(TranslationMode.AUTO)
    val mode: StateFlow<TranslationMode> = _mode.asStateFlow()

    private val _backgroundStyle = MutableStateFlow(loadSavedBackgroundStyle())
    val backgroundStyle: StateFlow<OverlayBackgroundStyle> = _backgroundStyle.asStateFlow()

    private val _contentStyle = MutableStateFlow(loadSavedContentStyle())
    val contentStyle: StateFlow<TranslationContentStyle> = _contentStyle.asStateFlow()

    private val _bubbleRangeMode = MutableStateFlow(loadSavedBubbleRangeMode())
    val bubbleRangeMode: StateFlow<BubbleRangeMode> = _bubbleRangeMode.asStateFlow()

    private val _status = MutableStateFlow(idleStatus())
    val status: StateFlow<BridgeStatus> = _status.asStateFlow()

    /** 현재 암호화된 PC Bluetooth 세션이 연결되어 있는지 여부. */
    val isConnected: Boolean
        get() = _status.value.stage == BridgeStage.CONNECTED && activeChannel != null

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var clientSocket: BluetoothSocket? = null

    @Volatile
    private var activeChannel: SecureChannel? = null

    @Volatile
    private var pendingCode: ByteArray? = null

    private val requestCounter = AtomicInteger(1)
    private val pendingRequests = ConcurrentHashMap<String, PendingRequest>()
    private val pendingImageRequests = ConcurrentHashMap<String, PendingImageRequest>()
    private val cache = LruCache<String, String>(256)

    private val listenTimeout = Runnable {
        if (_status.value.stage == BridgeStage.LISTENING) {
            closeSockets()
            _status.value = idleStatus(
                message = "연결 대기 시간(60초)이 초과되었습니다. 다시 시도해 주세요."
            )
        }
    }

    private fun savedPeerInfo(): Pair<String, String>? {
        val store = prefs ?: return null
        val addr = store.getString(KEY_PEER_ADDR, null)?.takeIf { it.isNotBlank() } ?: return null
        val key = store.getString(KEY_PEER_CODE, null)?.takeIf { it.length == 32 } ?: return null
        val name = store.getString(KEY_PEER_NAME, null)?.takeIf { it.isNotBlank() } ?: addr
        return addr to name
    }

    private fun savedPeerCode(address: String): ByteArray? {
        val store = prefs ?: return null
        if (store.getString(KEY_PEER_ADDR, null) != address) return null
        val hex = store.getString(KEY_PEER_CODE, null) ?: return null
        return hexToBytes(hex)
    }

    private fun savePairedPeer(address: String, name: String, code: ByteArray) {
        val hex = code.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        prefs?.edit()
            ?.putString(KEY_PEER_ADDR, address)
            ?.putString(KEY_PEER_NAME, name)
            ?.putString(KEY_PEER_CODE, hex)
            ?.apply()
    }

    /** 저장된 PC 연결 기록을 삭제합니다. */
    fun clearSavedPeer() {
        prefs?.edit()?.clear()?.apply()
        if (_status.value.stage == BridgeStage.IDLE) {
            _status.value = idleStatus("저장된 PC 연결 기록을 초기화했습니다.")
        }
    }

    private fun idleStatus(message: String = "PC와 연결되지 않았습니다."): BridgeStatus {
        val saved = savedPeerInfo()
        return BridgeStatus(
            stage = BridgeStage.IDLE,
            message = message,
            savedPeerAddress = saved?.first,
            savedPeerName = saved?.second
        )
    }

    /** 사용자가 선택한 번역 모드를 변경합니다. */
    fun setMode(newMode: TranslationMode) {
        _mode.value = newMode
    }

    /** 사용자가 선택한 번역 오버레이 배경 스타일을 변경하고 저장합니다. */
    fun setBackgroundStyle(style: OverlayBackgroundStyle) {
        _backgroundStyle.value = style
        prefs?.edit()?.putString(KEY_BG_STYLE, style.name)?.apply()
    }

    private fun loadSavedBackgroundStyle(): OverlayBackgroundStyle {
        val raw = prefs?.getString(KEY_BG_STYLE, null) ?: return OverlayBackgroundStyle.BLUR
        return runCatching { OverlayBackgroundStyle.valueOf(raw) }.getOrDefault(OverlayBackgroundStyle.BLUR)
    }

    /** 사용자가 선택한 콘텐츠 번역 스타일(웹툰/일반)을 변경하고 저장합니다. */
    fun setContentStyle(style: TranslationContentStyle) {
        _contentStyle.value = style
        prefs?.edit()?.putString(KEY_CONTENT_STYLE, style.name)?.apply()
    }

    private fun loadSavedContentStyle(): TranslationContentStyle {
        val raw = prefs?.getString(KEY_CONTENT_STYLE, null) ?: return TranslationContentStyle.WEBTOON
        return runCatching { TranslationContentStyle.valueOf(raw) }.getOrDefault(TranslationContentStyle.WEBTOON)
    }

    /** 사용자가 선택한 말풍선 인식 범위 모드를 변경하고 저장합니다. */
    fun setBubbleRangeMode(mode: BubbleRangeMode) {
        _bubbleRangeMode.value = mode
        prefs?.edit()?.putString(KEY_BUBBLE_RANGE_MODE, mode.name)?.apply()
    }

    private fun loadSavedBubbleRangeMode(): BubbleRangeMode {
        val raw = prefs?.getString(KEY_BUBBLE_RANGE_MODE, null) ?: return BubbleRangeMode.NORMAL
        return runCatching { BubbleRangeMode.valueOf(raw) }.getOrDefault(BubbleRangeMode.NORMAL)
    }

    /** 현재 설정된 모드와 연결 상태를 기준으로 PC 번역을 사용할지 판단합니다. */
    fun shouldUsePc(): Boolean = when (_mode.value) {
        TranslationMode.PC, TranslationMode.PC_IMAGE -> true
        TranslationMode.MOBILE -> false
        TranslationMode.AUTO -> isConnected
    }

    /**
     * 선택한 페어링 PC의 Bluetooth 접속을 최대 60초 동안 대기합니다.
     * - `useSavedKeyIfAvailable == true`이고 저장된 키가 있으면 일회용 코드 없이 바로 재연결을 대기합니다.
     * - 그렇지 않으면 일회용 32자리 암호화 코드를 생성해 `status.encryptionCode`로 노출합니다.
     */
    @SuppressLint("MissingPermission")
    fun startListening(
        adapter: BluetoothAdapter,
        peer: BluetoothDevice,
        useSavedKeyIfAvailable: Boolean = true
    ) {
        disconnectInternal(updateMessage = null)
        val peerLabel = peer.name?.takeIf { it.isNotBlank() } ?: peer.address
        val saved = savedPeerInfo()
        val server = try {
            if (adapter.bondedDevices.none { it.address == peer.address }) {
                _status.value = idleStatus("선택한 PC와 Bluetooth로 먼저 페어링해 주세요.")
                return
            }
            adapter.listenUsingRfcommWithServiceRecord("PhoneRemo", SERVICE_UUID)
        } catch (error: Exception) {
            _status.value = idleStatus(
                "Bluetooth 연결 대기를 시작할 수 없습니다: ${error.message ?: "권한/어댑터 확인"}"
            )
            return
        }

        val savedCode = if (useSavedKeyIfAvailable) savedPeerCode(peer.address) else null
        val isQuickReconnect = savedCode != null
        val code = savedCode ?: SecureChannel.newCode()
        // 연결 성공 시 저장할 수 있도록 핸드셰이크 전에 복사본 보관
        val codeCopy = code.copyOf()
        serverSocket = server
        pendingCode = code
        val displayCode = if (isQuickReconnect) null else SecureChannel.formatCode(code)
        val deadline = SystemClock.elapsedRealtime() + LISTEN_TIMEOUT_MS
        mainHandler.postDelayed(listenTimeout, LISTEN_TIMEOUT_MS)
        _status.value = BridgeStatus(
            stage = BridgeStage.LISTENING,
            message = if (isQuickReconnect) {
                "$peerLabel 빠른 재연결 대기 중 (PC에서 [연결]만 누르세요 · 최대 60초)"
            } else {
                "$peerLabel 연결 대기 중 (최대 60초)"
            },
            peerName = peerLabel,
            encryptionCode = displayCode,
            savedPeerAddress = saved?.first,
            savedPeerName = saved?.second
        )

        thread(name = "ImageTranslator-BT-Accept", isDaemon = true) {
            try {
                while (SystemClock.elapsedRealtime() < deadline && serverSocket === server) {
                    val socket = server.accept()
                    val allowed = try {
                        socket.remoteDevice.address == peer.address &&
                            socket.remoteDevice.bondState == BluetoothDevice.BOND_BONDED
                    } catch (_: RuntimeException) {
                        runCatching { socket.close() }
                        false
                    }
                    if (!allowed) {
                        runCatching { socket.close() }
                        continue
                    }

                    mainHandler.removeCallbacks(listenTimeout)
                    runCatching { server.close() }
                    serverSocket = null
                    clientSocket = socket

                    val channel = try {
                        SecureChannel.accept(
                            DataInputStream(socket.inputStream),
                            DataOutputStream(socket.outputStream),
                            code
                        )
                    } catch (error: IOException) {
                        codeCopy.fill(0)
                        if (clientSocket === socket) {
                            closeSockets()
                            if (isQuickReconnect) {
                                clearSavedPeer()
                                _status.value = idleStatus(
                                    "저장된 연결 키가 PC와 맞지 않습니다. [새 코드로 연결]을 이용해 주세요."
                                )
                            } else {
                                _status.value = idleStatus(
                                    "암호화 연결 확인에 실패했습니다. PC에 입력한 일회용 코드를 확인한 뒤 다시 시도해 주세요."
                                )
                            }
                        }
                        return@thread
                    } finally {
                        code.fill(0)
                        pendingCode = null
                    }

                    savePairedPeer(peer.address, peerLabel, codeCopy)
                    codeCopy.fill(0)
                    activeChannel = channel
                    _status.value = BridgeStatus(
                        stage = BridgeStage.CONNECTED,
                        message = "$peerLabel 연결됨 (암호화 로컬 AI 번역 사용 가능)",
                        peerName = peerLabel,
                        encryptionCode = null,
                        savedPeerAddress = peer.address,
                        savedPeerName = peerLabel
                    )
                    runReaderLoop(channel, peerLabel)
                    return@thread
                }
            } catch (error: IOException) {
                codeCopy.fill(0)
                if (serverSocket === server) {
                    mainHandler.removeCallbacks(listenTimeout)
                    closeSockets()
                    _status.value = idleStatus("연결 대기 중 오류: ${error.message ?: "소켓 종료"}")
                }
            }
        }
    }

    /** 현재 연결 또는 연결 대기를 즉시 종료합니다. */
    fun disconnect() {
        disconnectInternal("PC Bluetooth 연결이 해제되었습니다.")
    }

    /** PC 번역 메모리 캐시를 비웁니다. */
    fun clearCache() {
        synchronized(cache) { cache.evictAll() }
    }

    /**
     * 인식된 줄 목록(`lines`)을 PC 로컬 AI로 1회 일괄 번역 요청합니다.
     * - 연결되어 있지 않거나 오류·타임아웃 시 `onResult(null)`을 메인 스레드에서 호출합니다.
     */
    internal fun translate(
        lines: List<RecognizedLine>,
        forceRefresh: Boolean = false,
        onResult: (List<TranslatedLine>?) -> Unit
    ) {
        val channel = activeChannel
        if (channel == null || _status.value.stage != BridgeStage.CONNECTED) {
            mainHandler.post { onResult(null) }
            return
        }

        // 번역 대상 줄만 추려내고, 이미 한국어이거나 글자가 없는 줄은 제외합니다.
        val targets = mutableListOf<IndexedValue<RecognizedLine>>()
        val cachedResults = mutableMapOf<Int, String>()
        for ((index, line) in lines.withIndex()) {
            if (line.text.none(Char::isLetter) || line.languageTag == "ko") continue
            val cached = if (!forceRefresh) synchronized(cache) { cache.get(line.text) } else null
            if (cached != null) {
                cachedResults[index] = cached
            } else {
                targets.add(IndexedValue(index, line))
            }
        }

        if (targets.isEmpty()) {
            val mapped = lines.mapIndexed { index, line ->
                val text = cachedResults[index]
                TranslatedLine(line, korean = text, failed = false)
            }
            mainHandler.post { onResult(mapped) }
            return
        }

        val requestId = "req-${requestCounter.getAndIncrement()}"
        val sourceLang = targets.map { it.value.languageTag }
            .firstOrNull { it.isNotBlank() && it != "und" }
            ?: "auto"
        val payload = encodeTranslateRequest(requestId, sourceLang, "ko", targets)

        val timeoutRunnable = Runnable {
            val pending = pendingRequests.remove(requestId) ?: return@Runnable
            pending.onResult(null)
        }
        pendingRequests[requestId] = PendingRequest(lines, targets, cachedResults, timeoutRunnable, onResult)
        mainHandler.postDelayed(timeoutRunnable, TRANSLATE_TIMEOUT_MS)

        writerExecutor.execute {
            try {
                channel.writePacket(PACKET_TRANSLATE_REQUEST, payload)
            } catch (_: IOException) {
                val pending = pendingRequests.remove(requestId)
                if (pending != null) {
                    mainHandler.removeCallbacks(pending.timeout)
                    mainHandler.post { pending.onResult(null) }
                }
            }
        }
    }

    /**
     * 캡처된 비트맵을 JPEG(최대 변 1080px, 품질 75%)으로 압축해 PC로 전송하고,
     * PC OCR 및 로컬 AI 번역 결과를 원본 비트맵 좌표에 맞춰 반환합니다.
     */
    internal fun translateImage(
        bitmap: Bitmap,
        hints: List<RecognizedLine> = emptyList(),
        onResult: (ImageTranslateResult?) -> Unit
    ) {
        val channel = activeChannel
        if (channel == null || _status.value.stage != BridgeStage.CONNECTED ||
            bitmap.width <= 0 || bitmap.height <= 0
        ) {
            mainHandler.post { onResult(null) }
            return
        }

        val requestId = "img-${requestCounter.getAndIncrement()}"
        writerExecutor.execute {
            val origW = bitmap.width
            val origH = bitmap.height
            val maxSide = max(origW, origH)
            val scaledBitmap = if (maxSide > IMAGE_MAX_SIDE_PX) {
                val ratio = IMAGE_MAX_SIDE_PX.toFloat() / maxSide
                val targetW = (origW * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (origH * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            } else {
                bitmap
            }

            val scaleX = origW.toFloat() / scaledBitmap.width.coerceAtLeast(1)
            val scaleY = origH.toFloat() / scaledBitmap.height.coerceAtLeast(1)
            val jpegBytes = ByteArrayOutputStream().use { out ->
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, IMAGE_JPEG_QUALITY, out)
                out.toByteArray()
            }
            if (scaledBitmap !== bitmap) {
                scaledBitmap.recycle()
            }

            val hintsArray = JSONArray()
            for (line in hints) {
                val b = line.bounds ?: continue
                if (line.text.none(Char::isLetter) || line.languageTag == "ko") continue
                hintsArray.put(JSONObject().apply {
                    put("text", line.text)
                    put("left", (b.left / scaleX).roundToInt())
                    put("top", (b.top / scaleY).roundToInt())
                    put("right", (b.right / scaleX).roundToInt())
                    put("bottom", (b.bottom / scaleY).roundToInt())
                    put("language", line.languageTag)
                    put("line_height_px", (line.lineHeightPx / scaleY).roundToInt())
                })
            }
            val payload = JSONObject().apply {
                put("type", "translate_image")
                put("request_id", requestId)
                put("source_lang", "auto")
                put("target_lang", "ko")
                put("image_base64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                if (hintsArray.length() > 0) {
                    put("hints", hintsArray)
                }
            }.toString().toByteArray(Charsets.UTF_8)

            if (payload.size > MAX_PACKET_BODY) {
                mainHandler.post { onResult(null) }
                return@execute
            }

            val timeoutRunnable = Runnable {
                val pending = pendingImageRequests.remove(requestId) ?: return@Runnable
                pending.onResult(null)
            }
            pendingImageRequests[requestId] = PendingImageRequest(scaleX, scaleY, timeoutRunnable, onResult)
            mainHandler.postDelayed(timeoutRunnable, IMAGE_TRANSLATE_TIMEOUT_MS)

            try {
                channel.writePacket(PACKET_IMAGE_TRANSLATE_REQUEST, payload)
            } catch (_: IOException) {
                val pending = pendingImageRequests.remove(requestId)
                if (pending != null) {
                    mainHandler.removeCallbacks(pending.timeout)
                    mainHandler.post { pending.onResult(null) }
                }
            }
        }
    }

    private fun runReaderLoop(channel: SecureChannel, peerLabel: String) {
        try {
            while (activeChannel === channel) {
                val packet = channel.readPacket(MAX_PACKET_BODY)
                when (packet.kind) {
                    PACKET_TRANSLATE_RESPONSE -> handleTranslateResponse(packet.body)
                    PACKET_IMAGE_TRANSLATE_RESPONSE -> handleImageTranslateResponse(packet.body)
                }
            }
        } catch (_: IOException) {
            if (activeChannel === channel) {
                disconnectInternal("$peerLabel 와의 Bluetooth 연결이 끊어졌습니다.")
            }
        }
    }

    private fun handleImageTranslateResponse(body: ByteArray) {
        val root = runCatching { JSONObject(body.toString(Charsets.UTF_8)) }.getOrNull() ?: return
        val requestId = root.optString("request_id", "")
        val pending = pendingImageRequests.remove(requestId) ?: return
        mainHandler.removeCallbacks(pending.timeout)

        if (!root.optBoolean("ok", false)) {
            mainHandler.post { pending.onResult(null) }
            return
        }

        val imageBase64 = root.optString("image_base64", "").trim()
        val typesetBitmap = if (imageBase64.isNotEmpty()) {
            runCatching {
                val decoded = Base64.decode(imageBase64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(decoded, 0, decoded.size)
            }.getOrNull()
        } else {
            null
        }

        val rawLines = root.optJSONArray("lines") ?: JSONArray()
        val parsed = mutableListOf<TranslatedLine>()
        for (i in 0 until rawLines.length()) {
            val item = rawLines.optJSONObject(i) ?: continue
            val text = item.optString("text", "").trim()
            val korean = item.optString("korean", "").trim()
            if (text.isEmpty() || korean.isEmpty()) continue
            val left = (item.optInt("left", 0) * pending.scaleX).roundToInt()
            val top = (item.optInt("top", 0) * pending.scaleY).roundToInt()
            val right = (item.optInt("right", 0) * pending.scaleX).roundToInt()
            val bottom = (item.optInt("bottom", 0) * pending.scaleY).roundToInt()
            val language = item.optString("language", "")
            val lineHeight = (item.optInt("line_height_px", 0) * pending.scaleY).roundToInt().coerceAtLeast(1)
            val bounds = Rect(left, top, right.coerceAtLeast(left + 1), bottom.coerceAtLeast(top + 1))
            val recognized = RecognizedLine(
                text = text,
                bounds = bounds,
                languageTag = language,
                vertical = false,
                lineHeightPx = lineHeight
            )
            parsed.add(TranslatedLine(recognized, korean = korean))
        }
        mainHandler.post { pending.onResult(ImageTranslateResult(parsed, typesetBitmap)) }
    }

    private fun handleTranslateResponse(body: ByteArray) {
        val response = runCatching { decodeTranslateResponse(body) }.getOrNull() ?: return
        val pending = pendingRequests.remove(response.requestId) ?: return
        mainHandler.removeCallbacks(pending.timeout)

        if (!response.ok) {
            mainHandler.post { pending.onResult(null) }
            return
        }

        val translatedByLineIndex = HashMap<Int, String>(pending.cachedResults)
        if (response.blocks.isNotEmpty()) {
            for (target in pending.targets) {
                val translated = response.blocks[target.index]?.takeIf { it.isNotBlank() }
                if (translated != null) {
                    translatedByLineIndex[target.index] = translated
                    synchronized(cache) { cache.put(target.value.text, translated) }
                }
            }
        } else if (pending.targets.size == 1 && response.translatedText.isNotBlank()) {
            val single = pending.targets.first()
            translatedByLineIndex[single.index] = response.translatedText
            synchronized(cache) { cache.put(single.value.text, response.translatedText) }
        }

        val result = pending.allLines.mapIndexed { index, line ->
            when {
                line.text.none(Char::isLetter) || line.languageTag == "ko" -> TranslatedLine(line)
                translatedByLineIndex.containsKey(index) -> TranslatedLine(line, korean = translatedByLineIndex[index])
                else -> TranslatedLine(line, failed = true)
            }
        }
        mainHandler.post { pending.onResult(result) }
    }

    private fun disconnectInternal(updateMessage: String?) {
        mainHandler.removeCallbacks(listenTimeout)
        closeSockets()
        failAllPending()
        clearCache()
        if (updateMessage != null) {
            _status.value = idleStatus(updateMessage)
        }
    }

    private fun closeSockets() {
        pendingCode?.fill(0)
        pendingCode = null
        activeChannel = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { clientSocket?.close() }
        clientSocket = null
    }

    private fun failAllPending() {
        val keys = pendingRequests.keys.toList()
        for (key in keys) {
            val pending = pendingRequests.remove(key) ?: continue
            mainHandler.removeCallbacks(pending.timeout)
            mainHandler.post { pending.onResult(null) }
        }
        val imageKeys = pendingImageRequests.keys.toList()
        for (key in imageKeys) {
            val pending = pendingImageRequests.remove(key) ?: continue
            mainHandler.removeCallbacks(pending.timeout)
            mainHandler.post { pending.onResult(null) }
        }
    }

    private class PendingRequest(
        val allLines: List<RecognizedLine>,
        val targets: List<IndexedValue<RecognizedLine>>,
        val cachedResults: Map<Int, String>,
        val timeout: Runnable,
        val onResult: (List<TranslatedLine>?) -> Unit
    )

    private class PendingImageRequest(
        val scaleX: Float,
        val scaleY: Float,
        val timeout: Runnable,
        val onResult: (ImageTranslateResult?) -> Unit
    )

    companion object {
        /** `pcPython/phone_remote.py`와 동일한 Bluetooth RFCOMM 서비스 UUID. */
        val SERVICE_UUID: UUID = UUID.fromString("e8cb06f1-9d53-4d4b-9a57-91cc3761203e")
        internal const val PACKET_TRANSLATE_REQUEST = 0x10
        internal const val PACKET_TRANSLATE_RESPONSE = 0x11
        internal const val PACKET_IMAGE_TRANSLATE_REQUEST = 0x12
        internal const val PACKET_IMAGE_TRANSLATE_RESPONSE = 0x13
        internal const val MAX_PACKET_BODY = 2 * 1024 * 1024
        private const val IMAGE_MAX_SIDE_PX = 1080
        private const val IMAGE_JPEG_QUALITY = 75
        private const val LISTEN_TIMEOUT_MS = 60_000L
        private const val TRANSLATE_TIMEOUT_MS = 25_000L
        private const val IMAGE_TRANSLATE_TIMEOUT_MS = 60_000L
        private const val PREFS_NAME = "pc_bridge_prefs"
        private const val KEY_PEER_ADDR = "peer_address"
        private const val KEY_PEER_NAME = "peer_name"
        private const val KEY_PEER_CODE = "peer_code"
        private const val KEY_BG_STYLE = "overlay_bg_style"
        private const val KEY_CONTENT_STYLE = "translation_content_style"
        private const val KEY_BUBBLE_RANGE_MODE = "bubble_range_mode"

        internal fun hexToBytes(hex: String): ByteArray? {
            if (hex.length != 32 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return null
            }
            return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        /** Android OCR 줄 목록을 `pcPython/translator.py`의 `0x10` JSON 바이트 배열로 인코딩합니다. */
        internal fun encodeTranslateRequest(
            requestId: String,
            sourceLang: String,
            targetLang: String,
            targets: List<IndexedValue<RecognizedLine>>
        ): ByteArray {
            val blocksArray = JSONArray()
            for (target in targets) {
                val obj = JSONObject()
                obj.put("id", target.index)
                obj.put("text", target.value.text)
                target.value.bounds?.let { r ->
                    obj.put("bounds", JSONArray().apply {
                        put(r.left); put(r.top); put(r.right); put(r.bottom)
                    })
                }
                blocksArray.put(obj)
            }
            val root = JSONObject().apply {
                put("requestId", requestId)
                put("sourceLang", sourceLang)
                put("targetLang", targetLang)
                put("text", targets.joinToString("\n") { it.value.text })
                put("blocks", blocksArray)
            }
            return root.toString().toByteArray(Charsets.UTF_8)
        }

        /** PC의 `0x11` JSON 응답 바이트 배열을 `PcTranslateResponse`로 디코딩합니다. */
        internal fun decodeTranslateResponse(body: ByteArray): PcTranslateResponse {
            val root = JSONObject(body.toString(Charsets.UTF_8))
            val blocksMap = mutableMapOf<Int, String>()
            val rawBlocks = root.optJSONArray("blocks")
            if (rawBlocks != null) {
                for (i in 0 until rawBlocks.length()) {
                    val item = rawBlocks.optJSONObject(i) ?: continue
                    val id = item.optInt("id", -1)
                    val text = item.optString("translatedText", "").trim()
                    if (id >= 0 && text.isNotEmpty()) {
                        blocksMap[id] = text
                    }
                }
            }
            return PcTranslateResponse(
                requestId = root.optString("requestId", ""),
                ok = root.optBoolean("ok", false),
                translatedText = root.optString("translatedText", "").trim(),
                blocks = blocksMap,
                engine = root.optString("engine", ""),
                error = root.optString("error", "").takeIf { it.isNotEmpty() && it != "null" }
            )
        }
    }
}
