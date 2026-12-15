package com.spotifyhifi.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AndroidBridge implements Runnable, PlaybackService.CommandListener {
    private static final String TAG = "RefractBridge";
    private final Activity activity;
    private WeakReference<WebView> webViewRef;

    public AndroidBridge(Activity activity) {
        this.activity = activity;
        // Native playback commands (next/prev/error/state) are forwarded to JS.
        PlaybackService.setCommandListener(this);
    }

    /** Called by MainActivity once the WebView exists. */
    public void setWebView(WebView webView) {
        webViewRef = new WeakReference<>(webView);
    }

    @Override
    public void onCommand(final String command) {
        if (activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView webView = webViewRef != null ? webViewRef.get() : null;
                if (webView != null) {
                    // command is one of our fixed strings, never user input.
                    webView.evaluateJavascript(
                            "window.spotifyHiFiApp&&window.spotifyHiFiApp.onNativeCommand"
                                    + "&&window.spotifyHiFiApp.onNativeCommand('" + command + "')",
                            null);
                }
            }
        });
    }

    @JavascriptInterface
    public String resolveYouTubeId(String query) {
        if (query == null || query.trim().isEmpty()) return "";

        // 1. Primary: YouTube Innertube API (Ultra-fast JSON response ~150ms)
        try {
            String vid = resolveViaInnertube(query);
            if (vid != null && vid.length() == 11) {
                android.util.Log.d("RefractBridge", "Innertube resolved [" + query + "] -> " + vid);
                return vid;
            }
        } catch (Exception e) {
            android.util.Log.w("RefractBridge", "Innertube resolution failed: " + e.getMessage());
        }

        // 2. Fallback: Desktop Search Scraping with high buffer
        try {
            String vid = resolveViaDesktopSearch(query);
            if (vid != null && vid.length() == 11) {
                android.util.Log.d("RefractBridge", "Desktop scrape resolved [" + query + "] -> " + vid);
                return vid;
            }
        } catch (Exception e) {
            android.util.Log.w("RefractBridge", "Desktop scrape failed: " + e.getMessage());
        }

        return "";
    }

    private String resolveViaInnertube(String query) throws Exception {
        URL url = new URL("https://www.youtube.com/youtubei/v1/search");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(6000);
        conn.setDoOutput(true);

        String jsonPayload = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20240101.01.00\"}},\"query\":\"" 
            + query.replace("\"", "\\\"") + "\"}";

        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        Pattern pattern = Pattern.compile("\"videoId\":\\s*\"([a-zA-Z0-9_-]{11})\"");
        String line;
        String resolvedId = null;
        while ((line = reader.readLine()) != null) {
            Matcher m = pattern.matcher(line);
            if (m.find()) {
                resolvedId = m.group(1);
                break;
            }
        }
        reader.close();
        conn.disconnect();
        return resolvedId;
    }

    private String resolveViaDesktopSearch(String query) throws Exception {
        String encoded = URLEncoder.encode(query, "UTF-8");
        URL url = new URL("https://www.youtube.com/results?search_query=" + encoded);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(6000);

        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        Pattern pattern = Pattern.compile("\"videoId\":\"([a-zA-Z0-9_-]{11})\"");
        String line;
        String resolvedId = null;
        int totalRead = 0;
        while ((line = reader.readLine()) != null) {
            totalRead += line.length();
            Matcher m = pattern.matcher(line);
            if (m.find()) {
                resolvedId = m.group(1);
                break;
            }
            if (totalRead > 2000000) break; // up to 2MB
        }
        reader.close();
        conn.disconnect();
        return resolvedId;
    }


    // ------------------------------------------------ native background play

    /**
     * Resolve a direct audio-only stream URL for a videoId via the Innertube
     * player endpoint. Tries iOS then Android client contexts (these usually
     * return plain, unciphered URLs). Returns "" if only signatureCipher
     * formats are available or playback is not allowed — JS then falls back
     * to the YouTube iframe engine. Stream URLs expire after a few hours;
     * they are resolved fresh per track and never cached.
     */
    @JavascriptInterface
    public String resolveAudioStreamUrl(String videoId) {
        if (videoId == null || videoId.length() != 11) return "";
        String[][] clients = {
            // clientName, clientVersion, userAgent, extra client JSON
            {"IOS", "19.45.4",
             "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X)",
             "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\","
                     + "\"osName\":\"iPhone\",\"osVersion\":\"18.1.0.22B83\""},
            {"ANDROID", "19.09.37",
             "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip",
             "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\""},
        };
        for (String[] client : clients) {
            try {
                String url = resolveStreamViaPlayer(videoId, client);
                if (url != null && !url.isEmpty()) {
                    Log.d(TAG, "Audio stream resolved via " + client[0] + " for " + videoId);
                    return url;
                }
            } catch (Exception e) {
                Log.w(TAG, "Player resolve failed (" + client[0] + "): " + e.getMessage());
            }
        }
        Log.w(TAG, "No unciphered audio stream for " + videoId + "; JS will fall back");
        return "";
    }

    private String resolveStreamViaPlayer(String videoId, String[] client) throws Exception {
        URL url = new URL("https://www.youtube.com/youtubei/v1/player");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", client[2]);
        conn.setRequestProperty("X-YouTube-Client-Name", "IOS".equals(client[0]) ? "5" : "3");
        conn.setRequestProperty("X-YouTube-Client-Version", client[1]);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setDoOutput(true);

        String payload = "{\"context\":{\"client\":{\"clientName\":\"" + client[0]
                + "\",\"clientVersion\":\"" + client[1] + "\",\"hl\":\"en\",\"gl\":\"US\","
                + client[3] + "}},\"videoId\":\"" + videoId + "\","
                + "\"playbackContext\":{\"contentPlaybackContext\":"
                + "{\"html5Preference\":\"HTML5_PREF_WANTS\"}},"
                + "\"racyCheckOk\":true,\"contentCheckOk\":true}";

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }

        StringBuilder body = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) body.append(line);
        } finally {
            conn.disconnect();
        }

        JSONObject root = new JSONObject(body.toString());
        JSONObject status = root.optJSONObject("playabilityStatus");
        if (status != null && !"OK".equals(status.optString("status"))) {
            Log.w(TAG, "playabilityStatus=" + status.optString("status")
                    + " reason=" + status.optString("reason"));
            return "";
        }
        JSONObject streaming = root.optJSONObject("streamingData");
        if (streaming == null) return "";

        String bestUrl = "";
        long bestBitrate = -1;
        JSONArray[] formatLists = {
            streaming.optJSONArray("adaptiveFormats"),
            streaming.optJSONArray("formats"),
        };
        for (JSONArray formats : formatLists) {
            if (formats == null) continue;
            for (int i = 0; i < formats.length(); i++) {
                JSONObject format = formats.optJSONObject(i);
                if (format == null) continue;
                String mime = format.optString("mimeType", "");
                if (!mime.startsWith("audio/")) continue;
                String streamUrl = format.optString("url", "");
                if (streamUrl.isEmpty()) continue; // signatureCipher only: skip
                long bitrate = format.optLong("averageBitrate",
                        format.optLong("bitrate", 0));
                if (bitrate > bestBitrate) {
                    bestBitrate = bitrate;
                    bestUrl = streamUrl;
                }
            }
            if (!bestUrl.isEmpty()) break;
        }
        return bestUrl;
    }

    /**
     * Start native background playback for a track. Returns false when no
     * direct stream could be resolved, so JS can fall back to the iframe.
     * Runs on the JavascriptInterface thread, so network here is fine.
     */
    @JavascriptInterface
    public boolean playNativeTrack(String videoId, String title, String artist, String artwork) {
        try {
            String streamUrl = resolveAudioStreamUrl(videoId);
            if (streamUrl.isEmpty()) return false;

            PlaybackService service = PlaybackService.getInstance();
            if (service != null) {
                // Already foreground: call directly. startForegroundService()
                // from the background is forbidden on Android 12+.
                service.playTrack(streamUrl, title, artist, artwork);
                return true;
            }
            Intent intent = new Intent(activity, PlaybackService.class);
            intent.setAction(PlaybackService.ACTION_PLAY);
            intent.putExtra(PlaybackService.EXTRA_URL, streamUrl);
            intent.putExtra(PlaybackService.EXTRA_TITLE, title);
            intent.putExtra(PlaybackService.EXTRA_ARTIST, artist);
            intent.putExtra(PlaybackService.EXTRA_ARTWORK, artwork);
            if (Build.VERSION.SDK_INT >= 26) {
                activity.startForegroundService(intent);
            } else {
                activity.startService(intent);
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "playNativeTrack failed: " + e.getMessage());
            return false;
        }
    }

    @JavascriptInterface
    public void pauseNative() {
        PlaybackService service = PlaybackService.getInstance();
        if (service != null) service.pauseInternal();
    }

    @JavascriptInterface
    public void resumeNative() {
        PlaybackService service = PlaybackService.getInstance();
        if (service != null) service.resumeInternal();
    }

    @JavascriptInterface
    public void seekNative(int positionMs) {
        PlaybackService service = PlaybackService.getInstance();
        if (service != null) service.seekToInternal(positionMs);
    }

    @JavascriptInterface
    public void setNativeVolume(float volume) {
        PlaybackService service = PlaybackService.getInstance();
        if (service != null) service.setVolumeInternal(volume);
    }

    @JavascriptInterface
    public void stopNative() {
        PlaybackService service = PlaybackService.getInstance();
        if (service != null) service.stopPlayback();
    }

    /** JSON snapshot polled by JS to drive progress UI: {playing,positionMs,durationMs,title} */
    @JavascriptInterface
    public String getNativeState() {
        PlaybackService service = PlaybackService.getInstance();
        try {
            JSONObject state = new JSONObject();
            state.put("running", service != null);
            state.put("playing", service != null && service.isPlaying());
            state.put("positionMs", service != null ? service.getPositionMs() : 0);
            state.put("durationMs", service != null ? service.getDurationMs() : 0);
            state.put("title", service != null ? service.getCurrentTitle() : "");
            return state.toString();
        } catch (Exception e) {
            return "{\"running\":false,\"playing\":false,\"positionMs\":0,\"durationMs\":0}";
        }
    }

    @JavascriptInterface
    public void shareText(final String title, final String text) {
        if (activity != null) {
            activity.runOnUiThread(new ShareRunnable(activity, title, text));
        }
    }

    @JavascriptInterface
    public void closeApp() {
        if (activity != null) {
            activity.runOnUiThread(this);
        }
    }

    @Override
    public void run() {
        if (activity != null) {
            activity.finish();
        }
    }
}
