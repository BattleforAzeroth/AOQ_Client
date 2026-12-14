package com.example.qwenaudioaoqdemo;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.alibaba.aoq.clientsdk.AoqClientEngine;
import com.alibaba.aoq.clientsdk.AoqClientListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class MainActivity extends Activity {
    private static final int REQUEST_MICROPHONE = 1;
    private static final String[] MODEL_LABELS = {"Flash", "Plus"};
    private static final String[] MODEL_IDS = {
            "qwen-audio-3.1-realtime-flash",
            "qwen-audio-3.1-realtime-plus"
    };
    private static final String[] TRANSPORTS = {"AOQ", "WebSocket"};
    private static final int INPUT_RATE = 16_000;
    private static final int OUTPUT_RATE = 24_000;

    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService audioOutputExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean audioReady = new AtomicBoolean(false);
    private final Object audioTrackLock = new Object();

    private Spinner modelSpinner;
    private Spinner transportSpinner;
    private EditText apiKeyInput;
    private Button startButton;
    private Button stopButton;
    private TextView statusView;
    private TextView conversationView;

    private AoqClientEngine aoqEngine;
    private OkHttpClient okHttpClient;
    private WebSocket webSocket;
    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private Thread microphoneThread;
    private String selectedModel;
    private String selectedTransport;
    private String activeApiKey;
    private boolean assistantTextReceived;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        updateButtons(false);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        root.setPadding(padding, padding, padding, padding);

        TextView title = new TextView(this);
        title.setText("Qwen Audio 3.1 Realtime");
        title.setTextSize(22);
        root.addView(title);

        root.addView(label("模型"));
        modelSpinner = spinner(MODEL_LABELS);
        root.addView(modelSpinner);

        root.addView(label("传输协议"));
        transportSpinner = spinner(TRANSPORTS);
        root.addView(transportSpinner);

        root.addView(label("DashScope API Key"));
        apiKeyInput = new EditText(this);
        apiKeyInput.setSingleLine(true);
        apiKeyInput.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyInput.setHint("仅在本次运行中使用，不会写入 APK 或保存");
        root.addView(apiKeyInput);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        startButton = new Button(this);
        startButton.setText("开始对话");
        startButton.setOnClickListener(view -> onStartClicked());
        stopButton = new Button(this);
        stopButton.setText("停止");
        stopButton.setOnClickListener(view -> stopConversation());
        buttons.addView(startButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(stopButton, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(buttons);

        statusView = new TextView(this);
        statusView.setText("选择模型和协议后开始。轮次检测固定为 Smart Turn v2。");
        root.addView(statusView);

        ScrollView scrollView = new ScrollView(this);
        conversationView = new TextView(this);
        conversationView.setTextIsSelectable(true);
        conversationView.setPadding(0, dp(12), 0, dp(12));
        scrollView.addView(conversationView);
        root.addView(
                scrollView,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setPadding(0, dp(8), 0, 0);
        return view;
    }

    private Spinner spinner(String[] options) {
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        return spinner;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void onStartClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MICROPHONE);
            return;
        }
        startConversation();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MICROPHONE
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startConversation();
        } else if (requestCode == REQUEST_MICROPHONE) {
            showStatus("需要麦克风权限才能开始语音对话。");
        }
    }

    private void startConversation() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        selectedModel = MODEL_IDS[modelSpinner.getSelectedItemPosition()];
        selectedTransport = TRANSPORTS[transportSpinner.getSelectedItemPosition()];
        activeApiKey = apiKeyInput.getText().toString().trim();
        if (activeApiKey.isEmpty()) {
            running.set(false);
            updateButtons(false);
            showStatus("请填写 DashScope API Key。");
            return;
        }
        audioReady.set(false);
        conversationView.setText("");
        updateButtons(true);
        showStatus("正在连接 " + selectedModel + "（" + selectedTransport + "）…");

        if ("AOQ".equals(selectedTransport)) {
            networkExecutor.execute(this::connectAoq);
        } else {
            connectWebSocket();
        }
    }

    private void connectAoq() {
        String apiKey = activeApiKey;
        activeApiKey = null;
        try {
            JSONObject credentials = fetchAoqCredentials(selectedModel, apiKey);
            runOnUiThread(() -> {
                if (!running.get()) {
                    return;
                }
                try {
                    connectAoqEngine(credentials);
                } catch (Exception error) {
                    fail("AOQ 初始化失败：" + error.getMessage());
                }
            });
        } catch (Exception error) {
            fail("获取 AOQ 凭证失败：" + error.getMessage());
        }
    }

    private JSONObject fetchAoqCredentials(String model, String apiKey) throws Exception {
        String url = "https://maas.qianwenaiapi.com/api/v1/webrtc/realtime?model="
                + URLEncoder.encode(model, "UTF-8");
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(20_000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("x-dashscope-rtc-transport", "moq");
        try {
            try (java.io.OutputStream output = connection.getOutputStream()) {
                output.write("{}".getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            String body = readFully(stream);
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("HTTP " + status + ": " + body);
            }
            return new JSONObject(body);
        } finally {
            connection.disconnect();
        }
    }

    private String readFully(InputStream stream) throws Exception {
        if (stream == null) {
            return "";
        }
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toString("UTF-8");
        }
    }

    private void connectAoqEngine(JSONObject credentials) throws Exception {
        AoqClientEngine.AoqCreateConfig createConfig =
                new AoqClientEngine.AoqCreateConfig();
        createConfig.workDir = getFilesDir().getAbsolutePath();
        aoqEngine = AoqClientEngine.createEngine(
                this,
                createConfig,
                new AoqClientListener() {
                    @Override
                    public void onConnectionStatusChange(
                            AoqClientEngine.AoqConnectionStatus status) {
                        if (!running.get()) {
                            return;
                        }
                        showStatus("AOQ 状态：" + status.name());
                        if (status
                                == AoqClientEngine.AoqConnectionStatus
                                .AoqConnectionStatusConnected) {
                            sendAoqSessionUpdate();
                        } else if (status
                                == AoqClientEngine.AoqConnectionStatus
                                .AoqConnectionStatusFailed) {
                            fail("AOQ 连接失败。");
                        }
                    }

                    @Override
                    public void onDataMsg(AoqClientEngine.AoqDataMsg message) {
                        handleServerEvent(new String(message.data, StandardCharsets.UTF_8), true);
                    }

                    @Override
                    public void onError(int code, String message) {
                        fail("AOQ SDK 错误 " + code + "：" + message);
                    }
                });
        if (aoqEngine == null) {
            throw new IllegalStateException("AOQ SDK 未能创建引擎");
        }

        AoqClientEngine.AoqAudioCodecConfig encoder =
                new AoqClientEngine.AoqAudioCodecConfig();
        encoder.trackType = AoqClientEngine.AoqTrackType.AoqTrackTypeAudio;
        encoder.codecType = AoqClientEngine.AoqEncoderType.AoqEncoderTypeAudioOpus;
        encoder.sampleRate = INPUT_RATE;
        encoder.channel = 1;
        aoqEngine.setAudioEncoderConfig(encoder);

        AoqClientEngine.AoqAudioCodecConfig decoder =
                new AoqClientEngine.AoqAudioCodecConfig();
        decoder.trackType = AoqClientEngine.AoqTrackType.AoqTrackTypeAudio;
        decoder.codecType = AoqClientEngine.AoqEncoderType.AoqEncoderTypeAudioOpus;
        decoder.sampleRate = OUTPUT_RATE;
        decoder.channel = 1;
        aoqEngine.setAudioDecoderConfig(decoder);

        AoqClientEngine.AoqAudioCaptureConfig capture =
                new AoqClientEngine.AoqAudioCaptureConfig();
        capture.channel = 1;
        capture.isVoipMode = true;
        aoqEngine.startAudioCapture(capture);

        AoqClientEngine.AoqAudioPlaybackConfig playback =
                new AoqClientEngine.AoqAudioPlaybackConfig();
        playback.channel = 1;
        playback.isVoipMode = true;
        playback.isDefaultSpeaker = true;
        aoqEngine.startAudioPlayer(playback);

        AoqClientEngine.AoqConnectConfig config =
                new AoqClientEngine.AoqConnectConfig();
        config.token = credentials.getString("aoqTokenForClient");
        config.sid = credentials.getString("sid");
        config.certFingerprint = credentials.getString("clientRelayCertFingerprint");
        JSONObject extra = credentials.optJSONObject("extraInfo");
        config.workspaceIdHash = extra == null ? "" : extra.optString("workspaceIdHash", "");

        JSONArray endpoints = credentials.getJSONArray("clientRelayEndpoints");
        for (int index = 0; index < endpoints.length(); index++) {
            JSONObject item = endpoints.getJSONObject(index);
            AoqClientEngine.AoqRelayEndpoint endpoint =
                    new AoqClientEngine.AoqRelayEndpoint();
            endpoint.routeIndex = item.has("route_index")
                    ? item.optInt("route_index", index)
                    : index;
            endpoint.endpoint = item.getString("endpoint");
            endpoint.port = item.getInt("port");
            config.relayEndpoints.add(endpoint);
        }

        addTrack(config.publishTracks, AoqClientEngine.AoqTrackType.AoqTrackTypeAudio);
        addTrack(config.publishTracks, AoqClientEngine.AoqTrackType.AoqTrackTypeData);
        addTrack(config.subscribeTracks, AoqClientEngine.AoqTrackType.AoqTrackTypeAudio);
        addTrack(config.subscribeTracks, AoqClientEngine.AoqTrackType.AoqTrackTypeData);
        aoqEngine.enableSendMediaStream(
                AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, false);
        aoqEngine.connect(config);
    }

    private void addTrack(
            java.util.List<AoqClientEngine.AoqTrackParam> tracks,
            AoqClientEngine.AoqTrackType type) {
        AoqClientEngine.AoqTrackParam track = new AoqClientEngine.AoqTrackParam();
        track.trackType = type;
        tracks.add(track);
    }

    private void sendAoqSessionUpdate() {
        try {
            JSONObject event = sessionUpdate("pcm");
            AoqClientEngine.AoqDataMsg message = new AoqClientEngine.AoqDataMsg();
            message.data = event.toString().getBytes(StandardCharsets.UTF_8);
            aoqEngine.sendDataMsg(message);
        } catch (Exception error) {
            fail("发送 AOQ session.update 失败：" + error.getMessage());
        }
    }

    private void connectWebSocket() {
        String url = "wss://maas.qianwenaiapi.com/api-ws/v1/realtime?model="
                + selectedModel;
        Request request = new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + activeApiKey)
                .build();
        okHttpClient = new OkHttpClient.Builder().build();
        webSocket = okHttpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket socket, Response response) {
                if (!running.get()) {
                    socket.close(1000, "client stopped");
                    return;
                }
                activeApiKey = null;
                try {
                    socket.send(sessionUpdate("pcm16").toString());
                    showStatus("WebSocket 已连接，等待 session.updated…");
                } catch (Exception error) {
                    fail("发送 session.update 失败：" + error.getMessage());
                }
            }

            @Override
            public void onMessage(WebSocket socket, String text) {
                handleServerEvent(text, false);
            }

            @Override
            public void onFailure(WebSocket socket, Throwable error, Response response) {
                activeApiKey = null;
                if (running.get()) {
                    fail("WebSocket 连接失败：" + error.getMessage());
                }
            }

            @Override
            public void onClosed(WebSocket socket, int code, String reason) {
                if (running.get()) {
                    showStatus("WebSocket 已关闭：" + reason);
                    stopConversation();
                }
            }
        });
    }

    private JSONObject sessionUpdate(String audioFormat) throws Exception {
        JSONObject turnDetection = new JSONObject().put("type", "smart_turn_v2");
        JSONObject session = new JSONObject()
                .put("modalities", new JSONArray().put("text").put("audio"))
                .put("voice", "longanqian")
                .put("input_audio_format", audioFormat)
                .put("output_audio_format", audioFormat)
                .put("turn_detection", turnDetection);
        return new JSONObject()
                .put("type", "session.update")
                .put("session", session);
    }

    private void handleServerEvent(String message, boolean aoq) {
        if (!running.get()) {
            return;
        }
        try {
            JSONObject event = new JSONObject(message);
            String type = event.optString("type");
            if ("session.updated".equals(type)) {
                audioReady.set(true);
                if (aoq && aoqEngine != null) {
                    aoqEngine.enableSendMediaStream(
                            AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, true);
                } else if (!aoq) {
                    startWebSocketAudio();
                }
                showStatus("已就绪 · " + selectedModel + " · Smart Turn v2");
            } else if ("response.created".equals(type)) {
                assistantTextReceived = false;
            } else if ("response.audio.delta".equals(type) && !aoq) {
                byte[] audio = android.util.Base64.decode(
                        event.getString("delta"), android.util.Base64.DEFAULT);
                audioOutputExecutor.execute(() -> {
                    synchronized (audioTrackLock) {
                        AudioTrack track = audioTrack;
                        if (track != null && running.get()) {
                            int written = track.write(audio, 0, audio.length);
                            if (written < 0) {
                                fail("播放机器人音频失败，AudioTrack code=" + written);
                            }
                        }
                    }
                });
            } else if ("response.audio_transcript.delta".equals(type)) {
                assistantTextReceived = true;
                appendConversation("机器人", event.optString("delta"));
            } else if ("response.audio_transcript.done".equals(type)) {
                if (!assistantTextReceived) {
                    assistantTextReceived = true;
                    appendConversation("机器人", event.optString("transcript"));
                }
            } else if ("conversation.item.input_audio_transcription.completed".equals(type)) {
                appendConversation("用户", event.optString("transcript"));
            } else if ("input_audio_buffer.speech_started".equals(type)) {
                showStatus("检测到语音输入…");
            } else if ("response.done".equals(type)) {
                JSONObject response = event.optJSONObject("response");
                String state = response == null ? "unknown" : response.optString("status");
                if ("cancelled".equals(state) && !aoq) {
                    flushWebSocketAudio();
                }
                showStatus("回复结束：" + state);
            } else if ("error".equals(type)) {
                JSONObject error = event.optJSONObject("error");
                fail("Realtime API 错误：" + (error == null ? message : error.optString("message")));
            }
        } catch (Exception error) {
            showStatus("无法解析服务端事件：" + error.getMessage());
        }
    }

    private void startWebSocketAudio() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            fail("麦克风权限已被撤销，请重新授权。");
            return;
        }
        try {
            int minimum = AudioRecord.getMinBufferSize(
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufferSize = Math.max(minimum, INPUT_RATE * 2 / 5);
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize);
            int outputBufferSize = Math.max(
                    AudioTrack.getMinBufferSize(
                            OUTPUT_RATE,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT),
                    OUTPUT_RATE * 2 / 2);
            audioTrack = new AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    OUTPUT_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    outputBufferSize,
                    AudioTrack.MODE_STREAM);
            audioRecord.startRecording();
            audioTrack.play();
            microphoneThread = new Thread(this::sendMicrophoneAudio, "realtime-microphone");
            microphoneThread.start();
        } catch (Exception error) {
            fail("启动音频设备失败：" + error.getMessage());
        }
    }

    private void sendMicrophoneAudio() {
        byte[] buffer = new byte[640];
        while (running.get() && audioReady.get()) {
            AudioRecord recorder = audioRecord;
            if (recorder == null) {
                break;
            }
            int size = recorder.read(buffer, 0, buffer.length);
            if (size < 0) {
                fail("读取麦克风音频失败，AudioRecord code=" + size);
                break;
            }
            if (size == 0) {
                continue;
            }
            try {
                String encoded = android.util.Base64.encodeToString(
                        java.util.Arrays.copyOf(buffer, size),
                        android.util.Base64.NO_WRAP);
                JSONObject event = new JSONObject()
                        .put("type", "input_audio_buffer.append")
                        .put("audio", encoded);
                WebSocket socket = webSocket;
                if (socket == null || !socket.send(event.toString())) {
                    if (running.get()) {
                        fail("WebSocket 未能发送麦克风音频。");
                    }
                    break;
                }
            } catch (Exception error) {
                fail("发送麦克风音频失败：" + error.getMessage());
                break;
            }
        }
    }

    private void flushWebSocketAudio() {
        audioOutputExecutor.execute(() -> {
            synchronized (audioTrackLock) {
                AudioTrack track = audioTrack;
                if (track != null) {
                    track.pause();
                    track.flush();
                    track.play();
                }
            }
        });
    }

    private void stopConversation() {
        if (!running.getAndSet(false)) {
            return;
        }
        audioReady.set(false);
        activeApiKey = null;
        WebSocket socket = webSocket;
        webSocket = null;
        if (socket != null) {
            socket.close(1000, "client stopped");
        }
        if (aoqEngine != null) {
            aoqEngine.disconnect();
            AoqClientEngine.destroy();
            aoqEngine = null;
        }
        AudioRecord recorder = audioRecord;
        audioRecord = null;
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (IllegalStateException error) {
                android.util.Log.w("QwenRealtimeDemo", "AudioRecord stop failed", error);
            }
            recorder.release();
        }
        AudioTrack player = audioTrack;
        audioTrack = null;
        if (player != null) {
            audioOutputExecutor.execute(() -> {
                synchronized (audioTrackLock) {
                    try {
                        player.pause();
                        player.flush();
                    } finally {
                        player.release();
                    }
                }
            });
        }
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient = null;
        }
        runOnUiThread(() -> {
            apiKeyInput.setText("");
            updateButtons(false);
            statusView.setText("已停止。");
        });
    }

    private void fail(String message) {
        runOnUiThread(() -> {
            if (!running.get()) {
                return;
            }
            stopConversation();
            statusView.setText(message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }

    private void showStatus(String message) {
        runOnUiThread(() -> statusView.setText(message));
    }

    private void appendConversation(String speaker, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        runOnUiThread(() -> {
            conversationView.append(speaker + "：" + text);
            conversationView.append("\n");
        });
    }

    private void updateButtons(boolean active) {
        runOnUiThread(() -> {
            startButton.setEnabled(!active);
            stopButton.setEnabled(active);
            modelSpinner.setEnabled(!active);
            transportSpinner.setEnabled(!active);
            apiKeyInput.setEnabled(!active);
        });
    }

    @Override
    protected void onDestroy() {
        stopConversation();
        networkExecutor.shutdownNow();
        audioOutputExecutor.shutdown();
        super.onDestroy();
    }
}
