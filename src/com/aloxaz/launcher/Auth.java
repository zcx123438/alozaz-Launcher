package com.aloxaz.launcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/** 账号认证：离线登录 + 微软设备码登录。 */
public final class Auth {
    private static final String DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode";
    private static final String TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
    private static final String XBL_URL = "https://user.auth.xboxlive.com/user/authenticate";
    private static final String XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize";
    private static final String MC_LOGIN_URL = "https://api.minecraftservices.com/authentication/login_with_xbox";
    private static final String MC_PROFILE_URL = "https://api.minecraftservices.com/minecraft/profile";
    private static final String SCOPE = "XboxLive.signin offline_access";

    private static final Map<String, String> XSTS_ERRORS = new LinkedHashMap<>();
    static {
        XSTS_ERRORS.put("2148916233", "该微软账号还没有 Xbox 账号，请先到 xbox.com 创建。");
        XSTS_ERRORS.put("2148916235", "该账号所在地区不支持 Xbox Live。");
        XSTS_ERRORS.put("2148916236", "需要成人验证。");
        XSTS_ERRORS.put("2148916237", "需要成人验证。");
        XSTS_ERRORS.put("2148916238", "未满 18 岁的账号需要先加入家庭组（由成人账号添加）。");
    }

    private Auth() { }

    public static String dashedUuid(String hexOrUuid) {
        String h = hexOrUuid == null ? "" : hexOrUuid.replace("-", "");
        if (h.length() != 32) return hexOrUuid;
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16)
                + "-" + h.substring(16, 20) + "-" + h.substring(20, 32);
    }

    public static String offlineUuid(String name) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return dashedUuid(sb.toString());
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static Map<String, Object> offlineAccount(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) throw new IllegalArgumentException("玩家名不能为空");
        if (n.length() > 16) throw new IllegalArgumentException("玩家名不能超过 16 个字符");
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') throw new IllegalArgumentException("玩家名只能包含字母、数字和下划线");
        }
        String uid = offlineUuid(n);
        StringBuilder token = new StringBuilder();
        Random rnd = new Random();
        String hex = "0123456789abcdef";
        for (int i = 0; i < 32; i++) token.append(hex.charAt(rnd.nextInt(16)));
        Map<String, Object> acc = new LinkedHashMap<>();
        acc.put("id", "offline-" + uid);
        acc.put("type", "offline");
        acc.put("name", n);
        acc.put("uuid", uid);
        acc.put("access_token", token.toString());
        acc.put("refresh_token", "");
        acc.put("expires_at", 0L);
        acc.put("xuid", "");
        acc.put("user_type", "legacy");
        return acc;
    }

    public static Map<String, Object> msStart(String clientId) {
        if (clientId == null || clientId.isEmpty()) throw new IllegalArgumentException("请先在「设置」里填写微软应用 Client ID");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("scope", SCOPE);
        Net.Result r = Net.postForm(DEVICE_CODE_URL, form);
        if (r.status != 200 || !r.json.containsKey("device_code")) {
            throw new RuntimeException(Json.str(r.json.get("error_description"), "无法开始微软登录"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("device_code", r.json.get("device_code"));
        out.put("user_code", r.json.get("user_code"));
        out.put("verification_uri", Json.str(r.json.get("verification_uri"), "https://microsoft.com/link"));
        out.put("expires_in", Json.num(r.json.get("expires_in"), 900));
        out.put("interval", Json.num(r.json.get("interval"), 5));
        out.put("message", Json.str(r.json.get("message")));
        return out;
    }

    public static Map<String, Object> msPoll(String clientId, String deviceCode) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "urn:ietf:params:oauth:grant-type:device_code");
        form.put("client_id", clientId);
        form.put("device_code", deviceCode);
        Net.Result r = Net.postForm(TOKEN_URL, form);
        Map<String, Object> out = new LinkedHashMap<>();
        if (r.status == 200 && r.json.containsKey("access_token")) {
            out.put("status", "ok");
            out.put("account", finishTokens(r.json));
            return out;
        }
        String err = Json.str(r.json.get("error"));
        if ("authorization_pending".equals(err)) { out.put("status", "pending"); return out; }
        if ("slow_down".equals(err)) { out.put("status", "pending"); out.put("slow_down", true); return out; }
        if ("expired_token".equals(err)) { out.put("status", "error"); out.put("message", "登录码已过期，请重新获取。"); return out; }
        if ("authorization_declined".equals(err)) { out.put("status", "error"); out.put("message", "你取消了登录授权。"); return out; }
        out.put("status", "error");
        out.put("message", Json.str(r.json.get("error_description"), "登录失败（" + r.status + "）"));
        return out;
    }

    private static Map<String, Object> finishTokens(Map<String, Object> tokenData) {
        String access = Json.str(tokenData.get("access_token"));
        String refresh = Json.str(tokenData.get("refresh_token"));
        int expiresIn = Json.num(tokenData.get("expires_in"), 3600);

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("AuthMethod", "RPS");
        props.put("SiteName", "user.auth.xboxlive.com");
        props.put("RpsTicket", "d=" + access);
        Map<String, Object> xblReq = new LinkedHashMap<>();
        xblReq.put("Properties", props);
        xblReq.put("RelyingParty", "http://auth.xboxlive.com");
        xblReq.put("TokenType", "JWT");
        Net.Result xbl = Net.postJson(XBL_URL, xblReq);
        if (xbl.status != 200) throw new RuntimeException("Xbox Live 认证失败");
        String xblToken = Json.str(xbl.json.get("Token"));

        Map<String, Object> xstsProps = new LinkedHashMap<>();
        xstsProps.put("SandboxId", "RETAIL");
        xstsProps.put("UserTokens", java.util.Collections.singletonList(xblToken));
        Map<String, Object> xstsReq = new LinkedHashMap<>();
        xstsReq.put("Properties", xstsProps);
        xstsReq.put("RelyingParty", "rp://api.minecraftservices.com/");
        xstsReq.put("TokenType", "JWT");
        Net.Result xsts = Net.postJson(XSTS_URL, xstsReq);
        if (xsts.status != 200) {
            String xerr = Json.str(xsts.json.get("XErr"));
            throw new RuntimeException(XSTS_ERRORS.getOrDefault(xerr, "Xbox 授权失败（XErr=" + (xerr.isEmpty() ? String.valueOf(xsts.status) : xerr) + "）"));
        }
        String xstsToken = Json.str(xsts.json.get("Token"));
        String uhs = Json.str(Json.arr(Json.obj(xsts.json.get("DisplayClaims")).get("xui")).stream()
                .findFirst().map(o -> Json.obj(o).get("uhs")).orElse(""));

        Map<String, Object> mcReq = new LinkedHashMap<>();
        mcReq.put("identityToken", "XBL3.0 x=" + uhs + ";" + xstsToken);
        Net.Result mc = Net.postJson(MC_LOGIN_URL, mcReq);
        if (mc.status != 200 || !mc.json.containsKey("access_token")) {
            throw new RuntimeException("Minecraft 服务认证失败，请确认该账号已购买 Minecraft: Java 版");
        }
        String mcToken = Json.str(mc.json.get("access_token"));
        Net.Result profile = Net.getJsonAuth(MC_PROFILE_URL, mcToken);
        if (profile.status != 200 || !profile.json.containsKey("id")) {
            throw new RuntimeException("该微软账号下没有 Minecraft: Java 版档案");
        }
        Map<String, Object> acc = new LinkedHashMap<>();
        acc.put("id", "ms-" + Json.str(profile.json.get("id")));
        acc.put("type", "microsoft");
        acc.put("name", Json.str(profile.json.get("name")));
        acc.put("uuid", dashedUuid(Json.str(profile.json.get("id"))));
        acc.put("access_token", mcToken);
        acc.put("refresh_token", refresh);
        acc.put("expires_at", System.currentTimeMillis() / 1000 + expiresIn);
        acc.put("xuid", Json.str(profile.json.get("xuid")));
        acc.put("user_type", "msa");
        return acc;
    }

    public static Map<String, Object> msRefresh(Map<String, Object> account, String clientId) {
        String rt = Json.str(account.get("refresh_token"));
        if (rt.isEmpty()) throw new RuntimeException("登录状态已失效，请重新登录微软账号");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("client_id", clientId);
        form.put("refresh_token", rt);
        form.put("scope", SCOPE);
        Net.Result r = Net.postForm(TOKEN_URL, form);
        if (r.status != 200 || !r.json.containsKey("access_token")) {
            throw new RuntimeException("刷新微软登录失败，请重新登录");
        }
        Map<String, Object> fresh = finishTokens(r.json);
        fresh.put("id", account.get("id"));
        return fresh;
    }

    public static Map<String, Object> ensureValid(Map<String, Object> account, String clientId) {
        if (!"microsoft".equals(Json.str(account.get("type")))) return account;
        long expires = Json.num(account.get("expires_at"), 0L);
        if (expires > System.currentTimeMillis() / 1000 + 60 && !Json.str(account.get("access_token")).isEmpty())
            return account;
        return msRefresh(account, clientId);
    }
}
