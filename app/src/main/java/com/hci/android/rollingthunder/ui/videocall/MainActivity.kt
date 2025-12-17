package com.hci.android.rollingthunder.ui.videocall

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.webrtc.EglBase

import org.webrtc.SurfaceViewRenderer
import org.webrtc.RendererCommon
import org.webrtc.*

open class DefaultObserver : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
    override fun onStandardizedIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidate(candidate: IceCandidate?) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
    override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {}
    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(dataChannel: DataChannel?) {}
    override fun onRenegotiationNeeded() {}
    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    override fun onTrack(transceiver: RtpTransceiver?) {}
}
class MainActivity : AppCompatActivity() {

    companion object {
        const val TAG = "MainActivity"
        const val WS_URL = "wss://videocallhci.onrender.com"
        private const val PERMISSIONS_REQUEST_CODE = 100
    }

    // UI Elements
    private lateinit var participantVideoFrame: FrameLayout
    private lateinit var selfVideoFrame: FrameLayout
    private lateinit var btnVideo: ImageButton
    private lateinit var btnAudio: ImageButton
    private lateinit var btnEndCall: ImageButton
    private lateinit var tvStatus: TextView
    private lateinit var tvParticipantName: TextView

    // State
    private var isVideoOn = true
    private var isAudioOn = true
    private var roomId: String = ""
    private var userId: String = ""
    private var displayName: String = ""

    // WebRTC
    private var localRenderer: SurfaceViewRenderer? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrack: VideoTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null

    // WebSocket
    private var webSocket: WebSocket? = null
    private lateinit var client: OkHttpClient
    // Remote video
    private var remoteVideoTrack: VideoTrack? = null
    private lateinit var remoteRenderer: SurfaceViewRenderer
    private var eglBase: EglBase? = null
    // Camera
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var previewView: PreviewView

    private val stopMeetingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "STOP_MEETING") {
                Log.d(TAG, "STOP_MEETING received")
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        initViews()
        parseIntent()
        setupClickListeners()
        registerReceivers()

        // Initialize camera executor
        cameraExecutor = Executors.newSingleThreadExecutor()
        initializeWebRTC()
        createLocalMediaTracks()
        createPeerConnection()

        // Check permissions
        if (hasRequiredPermissions()) {
            startCamera()
            connectWebSocket()
        } else {
            requestPermissions()
        }
    }
    private fun initViews() {
        participantVideoFrame = findViewById(R.id.participant_video_frame)
        selfVideoFrame = findViewById(R.id.self_video_frame)
        btnVideo = findViewById(R.id.btn_video)
        btnAudio = findViewById(R.id.btn_audio)
        btnEndCall = findViewById(R.id.btn_end_call)

        tvStatus = TextView(this).apply {
            text = "Checking camera..."
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#66000000"))
        }

        tvParticipantName = TextView(this).apply {
            text = "Waiting for participant..."
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#66000000"))
        }

        val statusParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.CENTER
        }

        val nameParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            topMargin = 50
        }

        // Create EglBase for video rendering
        eglBase = EglBase.create()

        // Create remote video renderer
        remoteRenderer = SurfaceViewRenderer(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
        }

        remoteRenderer.init(eglBase?.eglBaseContext, null)
        participantVideoFrame.addView(remoteRenderer, 0)
        participantVideoFrame.addView(tvStatus, statusParams)
        participantVideoFrame.addView(tvParticipantName, nameParams)

        // Create PreviewView for camera (CameraX)
        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }

        selfVideoFrame.addView(previewView)

        // Add name overlay
        val selfName = TextView(this).apply {
            text = "You"
            textSize = 12f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#66000000"))
        }

        val selfParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            topMargin = 8
            leftMargin = 8
        }

        selfVideoFrame.addView(selfName, selfParams)
    }


    private fun parseIntent() {
        roomId = intent.getStringExtra("roomId") ?: "84vmze5"
        userId = intent.getStringExtra("userId") ?: "user_${System.currentTimeMillis()}"
        displayName = intent.getStringExtra("displayName") ?: "Android User"

        Log.d(TAG, "Room: $roomId, User: $userId, Name: $displayName")
    }

    private fun hasRequiredPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            ),
            PERMISSIONS_REQUEST_CODE
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSIONS_REQUEST_CODE) {
            if (grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startCamera()
                connectWebSocket()
            } else {
                Toast.makeText(this, "Camera and microphone permissions required", Toast.LENGTH_LONG).show()
                updateStatus("Permissions required")
                showMockSelfView()
                connectWebSocket()
            }
        }
    }

    // Camera Setup

    private fun initializeWebRTC() {
        try {
            // Initialize PeerConnectionFactory
            val options = PeerConnectionFactory.InitializationOptions.builder(this)
                .setEnableInternalTracer(true)
                .createInitializationOptions()

            PeerConnectionFactory.initialize(options)

            // Create PeerConnectionFactory
            val encoderFactory = DefaultVideoEncoderFactory(
                EglBase.create().eglBaseContext,
                true,
                true
            )
            val decoderFactory = DefaultVideoDecoderFactory(EglBase.create().eglBaseContext)

            peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()

            Log.d(TAG, "WebRTC initialized successfully")
            updateStatus("WebRTC ready")

        } catch (e: Exception) {
            Log.e(TAG, "WebRTC initialization failed", e)
            Toast.makeText(this, "WebRTC error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
    private fun createLocalMediaTracks() {
        try {
            // Create Audio Track
            val audioConstraints = MediaConstraints()
            val audioSource = peerConnectionFactory?.createAudioSource(audioConstraints)
            localAudioTrack = peerConnectionFactory?.createAudioTrack("local_audio", audioSource)

            Log.d(TAG, "Audio track created")

            // Create Video Track
            val videoCapturer = createVideoCapturer()
            if (videoCapturer != null) {
                val videoSource = peerConnectionFactory?.createVideoSource(false)
                localVideoTrack = peerConnectionFactory?.createVideoTrack("local_video", videoSource)
                Log.d(TAG, "Video track created, enabled: ${localVideoTrack?.enabled()}")


                localVideoTrack?.setEnabled(true)
                Log.d(TAG, "Video track explicitly enabled")
                // Start capturing
                val surfaceTextureHelper = SurfaceTextureHelper.create(
                    "CaptureThread",
                    eglBase?.eglBaseContext
                )
                videoCapturer.initialize(surfaceTextureHelper, this, videoSource?.capturerObserver)
                videoCapturer.startCapture(1280, 720, 30)

                this.videoCapturer = videoCapturer

                Log.d(TAG, "Video track created and capturing started")
            }

            updateStatus("Media tracks ready")

        } catch (e: Exception) {
            Log.e(TAG, "Error creating media tracks", e)
            Toast.makeText(this, "Media track error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder()
                .build()
                .also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

            val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA

            try {
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    this as LifecycleOwner,
                    cameraSelector,
                    preview
                )
                updateStatus("Camera started")
                Log.d(TAG, "Camera started successfully")
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_SHORT).show()
                showMockSelfView()
            }
        }, ContextCompat.getMainExecutor(this))
    }
    private fun createVideoCapturer(): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(this)

        // Try front camera first
        for (deviceName in enumerator.deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                val capturer = enumerator.createCapturer(deviceName, null)
                if (capturer != null) {
                    Log.d(TAG, "Using front camera: $deviceName")
                    return capturer
                }
            }
        }

        // Fallback to back camera
        for (deviceName in enumerator.deviceNames) {
            if (!enumerator.isFrontFacing(deviceName)) {
                val capturer = enumerator.createCapturer(deviceName, null)
                if (capturer != null) {
                    Log.d(TAG, "Using back camera: $deviceName")
                    return capturer
                }
            }
        }

        return null
    }
    private fun createPeerConnection() {
        try {
            // ICE servers (STUN servers help with NAT traversal)
            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
            )

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }

            // Create PeerConnection with observer
            peerConnection = peerConnectionFactory?.createPeerConnection(
                rtcConfig,
                object : DefaultObserver() {
                    override fun onIceCandidate(candidate: IceCandidate?) {
                        candidate?.let {
                            Log.d(TAG, "ICE candidate generated:")
                            Log.d(TAG, "  sdpMid: ${it.sdpMid}")
                            Log.d(TAG, "  sdpMLineIndex: ${it.sdpMLineIndex}")
                            Log.d(TAG, "  candidate: ${it.sdp}")

                            // Only send if we have valid values
                            if (it.sdpMid != null || it.sdpMLineIndex >= 0) {
                                val data = JSONObject().apply {
                                    put("sdpMid", it.sdpMid ?: "")
                                    put("sdpMLineIndex", it.sdpMLineIndex)
                                    put("candidate", it.sdp)
                                }
                                sendWebRTCMessage("webrtc-ice-candidate", data)
                                Log.d(TAG, "ICE candidate sent")
                            } else {
                                Log.e(TAG, "Invalid ICE candidate - skipping")
                            }
                        }
                    }

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        Log.d(TAG, "ICE connection state: $state")
                        runOnUiThread {
                            when (state) {
                                PeerConnection.IceConnectionState.CONNECTED -> {
                                    updateStatus("Connected")
                                    Toast.makeText(this@MainActivity, "Peer connected!", Toast.LENGTH_SHORT).show()
                                }
                                PeerConnection.IceConnectionState.DISCONNECTED -> {
                                    updateStatus("Disconnected")
                                }
                                PeerConnection.IceConnectionState.FAILED -> {
                                    updateStatus("Connection failed")
                                }
                                else -> {}
                            }
                        }
                    }

                    // ADDED THIS METHOD:
                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                        Log.d(TAG, "Remote track added")

                        runOnUiThread {
                            receiver?.track()?.let { track ->
                                if (track.kind() == "video") {
                                    Log.d(TAG, "Remote video track received")
                                    remoteVideoTrack = track as VideoTrack
                                    remoteVideoTrack?.addSink(remoteRenderer)

                                    // Hide status text, show participant name
                                    tvStatus.visibility = android.view.View.GONE
                                    tvParticipantName.visibility = android.view.View.VISIBLE

                                    Toast.makeText(this@MainActivity, "Video connected!", Toast.LENGTH_SHORT).show()
                                } else if (track.kind() == "audio") {
                                    Log.d(TAG, "Remote audio track received")
                                    Toast.makeText(this@MainActivity, "Audio connected!", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            )

            // Add local tracks to peer connection
            localAudioTrack?.let { peerConnection?.addTrack(it, listOf("local_stream")) }



            localVideoTrack?.let {
                Log.d(TAG, "Adding video track, enabled: ${it.enabled()}")
                peerConnection?.addTrack(it, listOf("local_stream"))
            }
            Log.d(TAG, "PeerConnection created with local tracks")
        } catch (e: Exception) {
            Log.e(TAG, "Error creating PeerConnection", e)
            Toast.makeText(this, "PeerConnection error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
    private fun showMockSelfView() {
        selfVideoFrame.removeAllViews()
        val selfMockView = TextView(this).apply {
            text = "\nCamera\n($displayName)\n"
            gravity = android.view.Gravity.CENTER
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#FF2196F3"))
        }
        selfVideoFrame.addView(selfMockView)
    }

    // Toggle camera on/off
    private fun toggleCamera() {
        isVideoOn = !isVideoOn

        val iconRes = if (isVideoOn) {
            if (hasRequiredPermissions()) {
                startCamera()
            }
            R.drawable.video_icon
        } else {
            cameraProvider?.unbindAll()
            showMockSelfView()
            R.drawable.no_video_icon
        }
        btnVideo.setImageResource(iconRes)

        Toast.makeText(this, "Video ${if (isVideoOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
    }

    // Rest of the WebSocket code remains the SAME...
    // Just change btnVideo.setOnClickListener to call toggleCamera()

    private fun setupClickListeners() {
        btnVideo.setOnClickListener {
            toggleCamera()  // Changed from toggleVideo()
        }

        btnAudio.setOnClickListener {
            isAudioOn = !isAudioOn

            val iconRes = if (isAudioOn) {
                R.drawable.unmute_icon
            } else {
                R.drawable.mute_icon
            }
            btnAudio.setImageResource(iconRes)

            Toast.makeText(this, "Audio ${if (isAudioOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            sendMediaControl("audio", isAudioOn)
        }

        btnEndCall.setOnClickListener {
            endCall()
        }
    }

    // Rest of the WebSocket functions remain EXACTLY THE SAME...
    // connectWebSocket(), sendJoinMessage(), handleWebSocketMessage(), etc.
    // Copy all those functions from your previous code without changes

    private fun connectWebSocket() {
        updateStatus("Connecting...")

        client = OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()

        val wsUrl = "$WS_URL?roomId=$roomId&participantId=$userId"
        Log.d(TAG, "WebSocket URL: $wsUrl")

        val request = Request.Builder()
            .url(wsUrl)
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WebSocket connected")
                runOnUiThread {
                    updateStatus("Connected")
                    Toast.makeText(this@MainActivity, "Connected to server", Toast.LENGTH_SHORT).show()
                    sendJoinMessage(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "Received: $text")
                handleWebSocketMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closing: $code - $reason")
                runOnUiThread {
                    updateStatus("Disconnected")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket error", t)
                runOnUiThread {
                    updateStatus("Connection failed")
                    showMockParticipant("John (Mock)")
                    Toast.makeText(this@MainActivity, "Using mock mode", Toast.LENGTH_LONG).show()
                }
            }
        }

        webSocket = client.newWebSocket(request, listener)
    }

    private fun sendJoinMessage(webSocket: WebSocket) {
        try {
            val joinMessage = JSONObject().apply {
                put("type", "join-room")
                put("roomId", roomId)
                put("participantId", userId)
                put("participantName", displayName)
                put("role", "user")
            }

            webSocket.send(joinMessage.toString())
            Log.d(TAG, "Sent join-room message")
            updateStatus("Joining room...")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending join message", e)
        }
    }

    private fun handleWebSocketMessage(message: String) {
        try {
            val json = JSONObject(message)
            val type = json.getString("type")

            runOnUiThread {
                when (type) {
                    "room-status" -> {
                        val status = json.getString("status")
                        Log.d(TAG, "Room status: $status")

                        if (status == "ready") {
                            val otherParticipant = json.optJSONObject("otherParticipant")
                            val otherName = otherParticipant?.optString("participantName", "Participant") ?: "Participant"

                            updateStatus("Call active")
                            showMockParticipant(otherName)
                            Toast.makeText(this, "Connected to $otherName", Toast.LENGTH_SHORT).show()

                            // Android ALWAYS creates offer (since browser has no camera)
                            Log.d(TAG, "🔥 Android creating offer (browser has no camera)")
                            createOffer()
                        }
                    }

                    "participant-joined" -> {
                        val participantName = json.optString("participantName", "Participant")

                        Log.d(TAG, "🔥 PARTICIPANT JOINED - Name: $participantName")

                        updateStatus("$participantName joined")
                        showMockParticipant(participantName)
                        Toast.makeText(this, "$participantName joined", Toast.LENGTH_SHORT).show()

                        // Android ALWAYS creates offer (since browser has no camera)
                        Log.d(TAG, "🔥 Android creating offer")
                        createOffer()
                    }

                    // ... rest of the cases remain the same
                    "participant-left" -> {
                        json.optString("participantId", "Unknown")
                        updateStatus("Participant left")
                        showMockParticipant("User left")
                        Toast.makeText(this, "Call ended", Toast.LENGTH_SHORT).show()
                    }

                    "chat-message" -> {
                        val sender = json.optString("senderName", "Unknown")
                        val msg = json.optString("message", "")
                        if (msg.isNotEmpty()) {
                            Log.d(TAG, "Chat from $sender: $msg")
                            Toast.makeText(this, "$sender: $msg", Toast.LENGTH_SHORT).show()
                        }
                    }

                    "webrtc-offer" -> {
                        Log.d(TAG, "Received WebRTC offer")
                        val data = json.getJSONObject("data")
                        val sdp = data.getString("sdp")
                        val type = data.getString("type")

                        handleRemoteOffer(sdp, type)
                    }

                    "webrtc-answer" -> {
                        Log.d(TAG, "Received WebRTC answer")
                        val data = json.optJSONObject("data") ?: json.optJSONObject("answer") ?: return@runOnUiThread
                        val sdp = data.getString("sdp")
                        val type = data.getString("type")

                        handleRemoteAnswer(sdp, type)
                    }

                    "webrtc-ice-candidate" -> {
                        Log.d(TAG, "Received ICE candidate")
                        val data = json.optJSONObject("data") ?: json.optJSONObject("candidate") ?: return@runOnUiThread
                        val sdpMid = data.getString("sdpMid")
                        val sdpMLineIndex = data.getInt("sdpMLineIndex")
                        val candidate = data.getString("candidate")

                        handleRemoteIceCandidate(sdpMid, sdpMLineIndex, candidate)
                    }

                    "error" -> {
                        val errorMsg = json.optString("message", "Unknown error")
                        updateStatus("Error: $errorMsg")
                        Toast.makeText(this, "Error: $errorMsg", Toast.LENGTH_LONG).show()
                    }

                    else -> {
                        Log.d(TAG, "Unknown message type: $type")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing message: $message", e)
        }
    }

    private fun showMockParticipant(name: String) {
        tvParticipantName.text = name

        participantVideoFrame.findViewById<TextView>(android.R.id.text1)?.let {
            participantVideoFrame.removeView(it)
        }

        val participantView = TextView(this).apply {
            id = android.R.id.text1
            text = "👤\n$name\n\n(WebSocket Connected)\n"
            gravity = android.view.Gravity.CENTER
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#FF4CAF50"))
        }

        participantVideoFrame.addView(participantView)
    }

    private fun updateStatus(text: String) {
        tvStatus.text = text
        Log.d(TAG, "Status: $text")
    }

    private fun sendMediaControl(mediaType: String, enabled: Boolean) {
        try {
            val controlMessage = JSONObject().apply {
                put("type", "admin-control-media")
                put("targetParticipantId", userId)
                put("mediaType", mediaType)
                put("enabled", enabled)
            }

            webSocket?.send(controlMessage.toString())
            Log.d(TAG, "Sent media control: $mediaType = $enabled")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media control", e)
        }
    }
    private fun sendWebRTCMessage(type: String, data: JSONObject) {
        try {
            val message = JSONObject().apply {
                put("type", type)
                put("roomId", roomId)
                put("participantId", userId)

                // For ICE candidates, use "candidate" key, not "data"
                if (type == "webrtc-ice-candidate") {
                    put("candidate", data)  // ✅ Changed from "data"
                } else if (type == "webrtc-offer") {
                    put("offer", data)
                } else if (type == "webrtc-answer") {
                    put("answer", data)
                } else {
                    put("data", data)
                }
            }

            Log.d(TAG, "📤 Sending: $type")
            Log.d(TAG, "📦 JSON: ${message.toString()}")
            webSocket?.send(message.toString())

        } catch (e: Exception) {
            Log.e(TAG, "Error sending WebRTC message", e)
        }
    }
    private fun createOffer() {
        Log.d(TAG, "createOffer() called")
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            Log.d(TAG, "Local description set")

                            // Send offer via WebSocket
                            try {
                                val data = JSONObject().apply {
                                    put("sdp", it.description)
                                    put("type", "offer")  // Hardcode it as lowercase "offer"
                                }
                                Log.d(TAG, "DATA TYPE CHECK: ${data.getString("type")}")
                                sendWebRTCMessage("webrtc-offer", data)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error sending offer", e)
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            Log.e(TAG, "Set local description failed: $error")
                        }

                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, it)
                }
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "Create offer failed: $error")
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, constraints)
    }
    private fun handleRemoteOffer(sdp: String, type: String) {
        val sessionDescription = SessionDescription(
            SessionDescription.Type.fromCanonicalForm(type),
            sdp
        )

        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                Log.d(TAG, "Remote description set, creating answer...")
                remoteDescriptionSet = true

                // ✅ Process any queued ICE candidates
                pendingIceCandidates.forEach { candidate ->
                    peerConnection?.addIceCandidate(candidate)
                    Log.d(TAG, "Added queued ICE candidate")
                }
                 pendingIceCandidates.clear()

                createAnswer()
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Set remote description failed: $error")
            }

            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, sessionDescription)
    }

    private fun handleRemoteAnswer(sdp: String, type: String) {
        val sessionDescription = SessionDescription(
            SessionDescription.Type.fromCanonicalForm(type),
            sdp
        )

        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                Log.d(TAG, "Remote answer set successfully")
                remoteDescriptionSet = true

                // ✅ Process any queued ICE candidates
                pendingIceCandidates.forEach { candidate ->
                    peerConnection?.addIceCandidate(candidate)
                    Log.d(TAG, "Added queued ICE candidate")
                }
                pendingIceCandidates.clear()
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Set remote answer failed: $error")
            }

            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, sessionDescription)
    }


    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false

    private fun handleRemoteIceCandidate(sdpMid: String, sdpMLineIndex: Int, candidate: String) {
        val iceCandidate = IceCandidate(sdpMid, sdpMLineIndex, candidate)

        if (remoteDescriptionSet) {
            peerConnection?.addIceCandidate(iceCandidate)
            Log.d(TAG, "ICE candidate added immediately")
        } else {
            pendingIceCandidates.add(iceCandidate)
            Log.d(TAG, "ICE candidate queued (remote description not set yet)")
        }
    }

    private fun createAnswer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }

        peerConnection?.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            Log.d(TAG, "Local answer set")

                            try {
                                val data = JSONObject().apply {
                                    put("sdp", it.description)
                                    put("type", "answer")  // ✅ FIXED: Was "offer", now "answer"
                                }
                                sendWebRTCMessage("webrtc-answer", data)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error sending answer", e)
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            Log.e(TAG, "Set local answer failed: $error")
                        }

                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, it)
                }
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "Create answer failed: $error")
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, constraints)
    }
    private fun endCall() {
        Log.d(TAG, "Ending call...")

        try {
            val leaveMessage = JSONObject().apply {
                put("type", "leave-room")
            }
            webSocket?.send(leaveMessage.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Error sending leave message", e)
        }

        webSocket?.close(1000, "User ended call")

        Toast.makeText(this, "Call ended", Toast.LENGTH_SHORT).show()

        Handler(Looper.getMainLooper()).postDelayed({
            finish()
        }, 1000)
    }

    private fun registerReceivers() {
        val filter = IntentFilter("STOP_MEETING")

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopMeetingReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stopMeetingReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        // Clean up WebRTC
        remoteVideoTrack?.removeSink(remoteRenderer)
        remoteVideoTrack?.dispose()
        localVideoTrack?.dispose()
        localAudioTrack?.dispose()

        videoCapturer?.stopCapture()
        videoCapturer?.dispose()

        peerConnection?.close()
        peerConnection?.dispose()

        remoteRenderer.release()
        eglBase?.release()

        peerConnectionFactory?.dispose()

        // Clean up camera
        cameraProvider?.unbindAll()
        cameraExecutor.shutdown()

        // Clean up WebSocket
        webSocket?.close(1000, "Activity destroyed")
        client.dispatcher.executorService.shutdown()

        try {
            unregisterReceiver(stopMeetingReceiver)
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering receiver", e)
        }

        Log.d(TAG, "Activity destroyed")
    }
}