package com.jayjay.jjremote;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to a Sony BRAVIA TV over the home Wi-Fi.
 * Supports two pairing styles:
 *  - "scalar" : /sony/accessControl actRegister + PIN (most 2013+ BRAVIA)
 *  - "cers"   : /cers/api/register + PIN (older Linux BRAVIA)
 * plus Pre-Shared Key (X-Auth-PSK) if the TV has that setting.
 */
public class SonyTv {

    public interface Logger { void log(String msg); }

    public static class Result {
        public int code;
        public String body = "";
        public Map<String, List<String>> headers = new HashMap<>();
        public String error;
        public boolean ok() { return error == null && code >= 200 && code < 300; }
        @Override public String toString() {
            if (error != null) return "ERROR " + error;
            String b = body == null ? "" : body.replaceAll("\\s+", " ");
            if (b.length() > 300) b = b.substring(0, 300) + "…";
            return "HTTP " + code + " " + b;
        }
    }

    public static final String CLIENT_NICK = "JJ Remote";

    public String ip = "";
    public String cookie = "";   // e.g. auth=XXXX
    public String psk = "";
    public String deviceId = "";  // JJRemote:uuid
    public String mode = "scalar"; // scalar | cers
    public final Map<String, String> codes = new HashMap<>();
    private final Logger logger;

    public SonyTv(Logger logger) {
        this.logger = logger;
        loadDefaultCodes();
    }

    private void log(String s) { if (logger != null) logger.log(s); }

    // ---------------------------------------------------------------- HTTP

    public Result http(String method, String url, String body, String contentType,
                       Map<String, String> extraHeaders, int timeoutMs) {
        Result r = new Result();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod(method);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
            if (psk != null && !psk.isEmpty()) c.setRequestProperty("X-Auth-PSK", psk);
            if (deviceId != null && !deviceId.isEmpty()) {
                c.setRequestProperty("X-CERS-DEVICE-ID", deviceId);
                c.setRequestProperty("X-CERS-DEVICE-INFO", "Android/JJRemote");
            }
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            }
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", contentType);
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = c.getOutputStream();
                os.write(bytes);
                os.close();
            }
            r.code = c.getResponseCode();
            Map<String, List<String>> h = c.getHeaderFields();
            if (h != null) r.headers = h;
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                is.close();
                r.body = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (SocketTimeoutException e) {
            r.error = "timeout (walang sagot ang TV)";
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
        return r;
    }

    private String base() { return "http://" + ip; }

    public Result rpc(String service, String method, Object params, String version) {
        try {
            JSONObject o = new JSONObject();
            o.put("method", method);
            JSONArray p;
            if (params instanceof JSONArray) p = (JSONArray) params;
            else { p = new JSONArray(); if (params != null) p.put(params); }
            o.put("params", p);
            o.put("id", (int) (System.currentTimeMillis() % 100000));
            o.put("version", version);
            return http("POST", base() + "/sony/" + service, o.toString(),
                    "application/json; charset=UTF-8", null, 4000);
        } catch (Exception e) {
            Result r = new Result();
            r.error = e.toString();
            return r;
        }
    }

    /** true if the JSON-RPC body has "result" and not "error". */
    public static boolean rpcOk(Result r) {
        if (!r.ok()) return false;
        try {
            JSONObject o = new JSONObject(r.body);
            return o.has("result") && !o.has("error");
        } catch (Exception e) { return false; }
    }

    // ---------------------------------------------------------------- Pairing

    private JSONArray registerParams() throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientid", deviceId);
        client.put("nickname", CLIENT_NICK);
        client.put("level", "private");
        JSONArray funcs = new JSONArray();
        JSONObject wol = new JSONObject();
        wol.put("value", "yes");
        wol.put("function", "WOL");
        funcs.put(wol);
        JSONArray p = new JSONArray();
        p.put(client);
        p.put(funcs);
        return p;
    }

    /**
     * Step 1: ask the TV to show a PIN.
     * Returns: "pin" = PIN is now on TV, "ok" = already paired (cookie renewed), or an error message.
     */
    public String pairStart() {
        try {
            String savedCookie = cookie;
            cookie = "";
            Result r = rpc("accessControl", "actRegister", registerParams(), "1.0");
            log("actRegister → " + r);
            if (r.code == 401) { mode = "scalar"; return "pin"; }
            if (r.ok()) {
                String ck = extractAuthCookie(r);
                if (ck != null) { cookie = ck; mode = "scalar"; return "ok"; }
                cookie = savedCookie;
                if (rpcOk(r)) { mode = "scalar"; return "ok"; }
            }
            // Fallback: older CERS registration
            String url = base() + "/cers/api/register?name=" + URLEncoder.encode(CLIENT_NICK, "UTF-8")
                    + "&registrationType=initial&deviceId=" + URLEncoder.encode(deviceId, "UTF-8");
            Result c = http("GET", url, null, null, null, 4000);
            log("cers register → " + c);
            if (c.code == 401) { mode = "cers"; return "pin"; }
            if (c.ok()) { mode = "cers"; return "ok"; }
            cookie = savedCookie;
            if (r.error != null) return "Hindi maabot ang TV sa " + ip + ". " + r.error;
            return "Hindi tinanggap ng TV ang pairing (HTTP " + r.code + "). Tingnan ang Diagnostics.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** Step 2: send the PIN shown on the TV. Returns null if success, else error text. */
    public String pairWithPin(String pin) {
        try {
            String auth = "Basic " + Base64.encodeToString((":" + pin.trim()).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", auth);
            if ("cers".equals(mode)) {
                String url = base() + "/cers/api/register?name=" + URLEncoder.encode(CLIENT_NICK, "UTF-8")
                        + "&registrationType=new&deviceId=" + URLEncoder.encode(deviceId, "UTF-8");
                Result c = http("GET", url, null, null, h, 5000);
                log("cers PIN → " + c);
                if (c.ok()) {
                    String ck = extractAuthCookie(c);
                    if (ck != null) cookie = ck;
                    return null;
                }
                return "Mali ang PIN o tinanggihan ng TV (HTTP " + c.code + ")";
            }
            cookie = "";
            JSONObject o = new JSONObject();
            o.put("method", "actRegister");
            o.put("params", registerParams());
            o.put("id", 8);
            o.put("version", "1.0");
            Result r = http("POST", base() + "/sony/accessControl", o.toString(),
                    "application/json; charset=UTF-8", h, 5000);
            log("PIN → " + r);
            if (r.ok()) {
                String ck = extractAuthCookie(r);
                if (ck != null) { cookie = ck; return null; }
                return "Walang auth cookie na ibinigay ang TV. Subukan ulit.";
            }
            return "Mali ang PIN o tinanggihan ng TV (HTTP " + r.code + ")";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String extractAuthCookie(Result r) {
        for (Map.Entry<String, List<String>> e : r.headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String v : e.getValue()) {
                Matcher m = Pattern.compile("(auth=[^;]+)").matcher(v);
                if (m.find()) return m.group(1);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- Remote keys

    public Result sendIrcc(String code) {
        String xml = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:X_SendIRCC xmlns:u=\"urn:schemas-sony-com:service:IRCC:1\">"
                + "<IRCCCode>" + code + "</IRCCCode>"
                + "</u:X_SendIRCC></s:Body></s:Envelope>";
        Map<String, String> h = new HashMap<>();
        h.put("SOAPACTION", "\"urn:schemas-sony-com:service:IRCC:1#X_SendIRCC\"");
        return http("POST", base() + "/sony/IRCC", xml, "text/xml; charset=UTF-8", h, 3000);
    }

    /** Sends a named key (e.g. "VolumeUp"). Tries several name aliases. */
    public Result sendKey(String... names) {
        for (String n : names) {
            String code = codes.get(n.toLowerCase(Locale.ROOT));
            if (code != null) return sendIrcc(code);
        }
        Result r = new Result();
        r.error = "Walang code para sa " + names[0];
        return r;
    }

    /** Reads the TV's own list of IR codes (no auth needed on most models). */
    public int loadCodesFromTv() {
        Result r = rpc("system", "getRemoteControllerInfo", null, "1.0");
        log("getRemoteControllerInfo → " + (r.ok() ? "HTTP " + r.code : r.toString()));
        int count = 0;
        try {
            if (!r.ok()) return 0;
            JSONObject o = new JSONObject(r.body);
            JSONArray res = o.getJSONArray("result");
            JSONArray list = res.getJSONArray(1);
            for (int i = 0; i < list.length(); i++) {
                JSONObject k = list.getJSONObject(i);
                codes.put(k.getString("name").toLowerCase(Locale.ROOT), k.getString("value"));
                count++;
            }
        } catch (Exception e) {
            log("Hindi mabasa ang code list: " + e.getMessage());
        }
        return count;
    }

    private void loadDefaultCodes() {
        String[][] d = {
                {"PowerOff", "AAAAAQAAAAEAAAAvAw=="}, {"TvPower", "AAAAAQAAAAEAAAAVAw=="},
                {"Power", "AAAAAQAAAAEAAAAVAw=="},
                {"Up", "AAAAAQAAAAEAAAB0Aw=="}, {"Down", "AAAAAQAAAAEAAAB1Aw=="},
                {"Left", "AAAAAQAAAAEAAAA0Aw=="}, {"Right", "AAAAAQAAAAEAAAAzAw=="},
                {"Confirm", "AAAAAQAAAAEAAABlAw=="}, {"Home", "AAAAAQAAAAEAAABgAw=="},
                {"Return", "AAAAAgAAAJcAAAAjAw=="}, {"Options", "AAAAAgAAAJcAAAA2Aw=="},
                {"VolumeUp", "AAAAAQAAAAEAAAASAw=="}, {"VolumeDown", "AAAAAQAAAAEAAAATAw=="},
                {"Mute", "AAAAAQAAAAEAAAAUAw=="}, {"ChannelUp", "AAAAAQAAAAEAAAAQAw=="},
                {"ChannelDown", "AAAAAQAAAAEAAAARAw=="}, {"Input", "AAAAAQAAAAEAAAAlAw=="},
                {"Play", "AAAAAgAAAJcAAAAaAw=="}, {"Pause", "AAAAAgAAAJcAAAAZAw=="},
                {"Stop", "AAAAAgAAAJcAAAAYAw=="}, {"Forward", "AAAAAgAAAJcAAAAcAw=="},
                {"Rewind", "AAAAAgAAAJcAAAAbAw=="}, {"Netflix", "AAAAAgAAABoAAAB8Aw=="},
                {"YouTube", "AAAAAgAAAMQAAABHAw=="},
                {"Num0", "AAAAAQAAAAEAAAAJAw=="}, {"Num1", "AAAAAQAAAAEAAAAAAw=="},
                {"Num2", "AAAAAQAAAAEAAAABAw=="}, {"Num3", "AAAAAQAAAAEAAAACAw=="},
                {"Num4", "AAAAAQAAAAEAAAADAw=="}, {"Num5", "AAAAAQAAAAEAAAAEAw=="},
                {"Num6", "AAAAAQAAAAEAAAAFAw=="}, {"Num7", "AAAAAQAAAAEAAAAGAw=="},
                {"Num8", "AAAAAQAAAAEAAAAHAw=="}, {"Num9", "AAAAAQAAAAEAAAAIAw=="},
        };
        for (String[] p : d) codes.put(p[0].toLowerCase(Locale.ROOT), p[1]);
    }

    // ---------------------------------------------------------------- Text input

    /** Puts text into the TV's open text box. Returns a short status string; starts with "OK" on success. */
    public String sendText(String text) {
        try {
            if (!"cers".equals(mode)) {
                JSONArray p1 = new JSONArray();
                p1.put(text);
                Result r = rpc("appControl", "setTextForm", p1, "1.0");
                log("setTextForm v1.0 → " + r);
                if (rpcOk(r)) return "OK";
                JSONObject t = new JSONObject();
                t.put("text", text);
                Result r2 = rpc("appControl", "setTextForm", t, "1.1");
                log("setTextForm v1.1 → " + r2);
                if (rpcOk(r2)) return "OK";
                if (r.code == 403 || r2.code == 403 || r.code == 401) return "Kailangang i-pair ulit ang TV (403).";
                String err = errorText(r2.body);
                if (err.contains("40005") || err.toLowerCase(Locale.ROOT).contains("display")) {
                    return "Walang bukas na text box sa TV. Buksan muna ang search box sa TV.";
                }
            }
            // CERS fallback
            String url = base() + "/cers/api/sendText?text=" + URLEncoder.encode(text, "UTF-8");
            Result c = http("GET", url, null, null, null, 4000);
            log("cers sendText → " + c);
            if (c.ok()) return "OK";
            return "Hindi tinanggap ng TV ang text. Buksan muna ang search box sa TV, tapos subukan ulit.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String errorText(String body) {
        try {
            JSONObject o = new JSONObject(body);
            if (o.has("error")) return o.get("error").toString();
        } catch (Exception ignored) { }
        return "";
    }

    // ---------------------------------------------------------------- Power

    public String macAddress = "";

    public void fetchMac() {
        Result r = rpc("system", "getSystemInformation", null, "1.0");
        log("getSystemInformation → " + r);
        try {
            JSONObject o = new JSONObject(r.body).getJSONArray("result").getJSONObject(0);
            String mac = o.optString("macAddr", "");
            if (mac.length() >= 12) macAddress = mac;
        } catch (Exception ignored) { }
    }

    public void powerOn() {
        if (macAddress != null && !macAddress.isEmpty()) sendWol(macAddress);
        JSONObject s = new JSONObject();
        try { s.put("status", true); } catch (Exception ignored) { }
        Result r = rpc("system", "setPowerStatus", s, "1.0");
        log("setPowerStatus(on) → " + r);
    }

    private void sendWol(String mac) {
        try {
            String hex = mac.replaceAll("[^0-9A-Fa-f]", "");
            byte[] m = new byte[6];
            for (int i = 0; i < 6; i++) m[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            byte[] pkt = new byte[6 + 16 * 6];
            for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
            for (int i = 6; i < pkt.length; i += 6) System.arraycopy(m, 0, pkt, i, 6);
            DatagramSocket s = new DatagramSocket();
            s.setBroadcast(true);
            s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName("255.255.255.255"), 9));
            if (ip != null && !ip.isEmpty()) {
                String[] parts = ip.split("\\.");
                if (parts.length == 4) {
                    String bc = parts[0] + "." + parts[1] + "." + parts[2] + ".255";
                    s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(bc), 9));
                }
            }
            s.close();
            log("Wake-on-LAN sent to " + mac);
        } catch (Exception e) {
            log("WOL error: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- Discovery

    /** SSDP search on the Wi-Fi. Returns list of "ip|name". */
    public static List<String> discover(Logger logger, int waitMs) {
        Set<String> found = new LinkedHashSet<>();
        String[] targets = {
                "urn:schemas-sony-com:service:ScalarWebAPI:1",
                "urn:schemas-sony-com:service:IRCC:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1"
        };
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(500);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            for (String st : targets) {
                String msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\n\r\n";
                byte[] b = msg.getBytes(StandardCharsets.US_ASCII);
                sock.send(new DatagramPacket(b, b.length, group, 1900));
            }
            long end = System.currentTimeMillis() + waitMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    String resp = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    String low = resp.toLowerCase(Locale.ROOT);
                    String host = p.getAddress().getHostAddress();
                    boolean sony = low.contains("sony") || low.contains("bravia");
                    if (sony) found.add(host + "|Sony TV");
                    else if (low.contains("mediarenderer")) found.add(host + "|Device (baka TV)");
                } catch (SocketTimeoutException ignored) { }
            }
        } catch (Exception e) {
            if (logger != null) logger.log("Discovery error: " + e.getMessage());
        } finally {
            if (sock != null) sock.close();
        }
        // keep Sony entries first and de-duplicate by IP
        List<String> out = new ArrayList<>();
        Set<String> ips = new LinkedHashSet<>();
        for (String f : found) if (f.endsWith("Sony TV") && ips.add(f.split("\\|")[0])) out.add(f);
        for (String f : found) if (ips.add(f.split("\\|")[0])) out.add(f);
        return out;
    }
}
