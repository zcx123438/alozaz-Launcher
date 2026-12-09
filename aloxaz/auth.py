"""账号认证：离线登录 + 微软设备码登录（Device Code Flow）。"""
from __future__ import annotations

import hashlib
import random
import string
import time
import urllib.parse

from . import net

DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"
TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
XBL_URL = "https://user.auth.xboxlive.com/user/authenticate"
XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize"
MC_LOGIN_URL = "https://api.minecraftservices.com/authentication/login_with_xbox"
MC_PROFILE_URL = "https://api.minecraftservices.com/minecraft/profile"

SCOPE = "XboxLive.signin offline_access"

XSTS_ERRORS = {
    "2148916233": "该微软账号还没有 Xbox 账号，请先到 xbox.com 创建。",
    "2148916235": "该账号所在地区不支持 Xbox Live。",
    "2148916236": "需要成人验证。",
    "2148916237": "需要成人验证。",
    "2148916238": "未满 18 岁的账号需要先加入家庭组（由成人账号添加）。",
}


def dashed_uuid(hex_or_uuid: str) -> str:
    h = hex_or_uuid.replace("-", "")
    if len(h) != 32:
        return hex_or_uuid
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


# ---------------------------------------------------------------- 离线账号
def offline_uuid(name: str) -> str:
    digest = hashlib.md5(f"OfflinePlayer:{name}".encode("utf-8")).hexdigest()
    return dashed_uuid(digest)


def offline_account(name: str) -> dict:
    name = name.strip()
    if not name:
        raise ValueError("玩家名不能为空")
    if len(name) > 16:
        raise ValueError("玩家名不能超过 16 个字符")
    if not all(c.isalnum() or c == "_" for c in name):
        raise ValueError("玩家名只能包含字母、数字和下划线")
    uid = offline_uuid(name)
    token = "".join(random.choice(string.hexdigits.lower()) for _ in range(32))
    return {
        "id": f"offline-{uid}",
        "type": "offline",
        "name": name,
        "uuid": uid,
        "access_token": token,
        "refresh_token": "",
        "expires_at": 0,
        "xuid": "",
        "user_type": "legacy",
    }


# ---------------------------------------------------------------- 微软登录
def ms_start(client_id: str) -> dict:
    if not client_id:
        raise ValueError("请先在「设置」里填写微软应用 Client ID")
    status, data = net.post_form(DEVICE_CODE_URL, {
        "client_id": client_id,
        "scope": SCOPE,
    })
    if status != 200 or "device_code" not in data:
        raise RuntimeError(data.get("error_description") or "无法开始微软登录")
    return {
        "device_code": data["device_code"],
        "user_code": data["user_code"],
        "verification_uri": data.get("verification_uri") or "https://microsoft.com/link",
        "expires_in": data.get("expires_in", 900),
        "interval": data.get("interval", 5),
        "message": data.get("message", ""),
    }


def ms_poll(client_id: str, device_code: str) -> dict:
    """返回 {'status': 'pending'|'ok'|'error', ...}。"""
    status, data = net.post_form(TOKEN_URL, {
        "grant_type": "urn:ietf:params:oauth:grant-type:device_code",
        "client_id": client_id,
        "device_code": device_code,
    })
    if status == 200 and data.get("access_token"):
        account = _ms_finish_tokens(data)
        return {"status": "ok", "account": account}
    err = data.get("error")
    if err == "authorization_pending":
        return {"status": "pending"}
    if err == "slow_down":
        return {"status": "pending", "slow_down": True}
    if err == "expired_token":
        return {"status": "error", "message": "登录码已过期，请重新获取。"}
    if err == "authorization_declined":
        return {"status": "error", "message": "你取消了登录授权。"}
    return {"status": "error", "message": data.get("error_description") or f"登录失败（{status}）"}


def _ms_finish_tokens(token_data: dict) -> dict:
    access = token_data["access_token"]
    refresh = token_data.get("refresh_token", "")
    expires_in = token_data.get("expires_in", 3600)

    status, xbl = net.post_json(XBL_URL, {
        "Properties": {"AuthMethod": "RPS", "SiteName": "user.auth.xboxlive.com",
                       "RpsTicket": f"d={access}"},
        "RelyingParty": "http://auth.xboxlive.com",
        "TokenType": "JWT",
    })
    if status != 200:
        raise RuntimeError("Xbox Live 认证失败")
    xbl_token = xbl["Token"]

    status, xsts = net.post_json(XSTS_URL, {
        "Properties": {"SandboxId": "RETAIL", "UserTokens": [xbl_token]},
        "RelyingParty": "rp://api.minecraftservices.com/",
        "TokenType": "JWT",
    })
    if status != 200:
        xerr = str(xsts.get("XErr", ""))
        raise RuntimeError(XSTS_ERRORS.get(xerr, f"Xbox 授权失败（XErr={xerr or status}）"))
    xsts_token = xsts["Token"]
    uhs = xsts["DisplayClaims"]["xui"][0]["uhs"]

    status, mc = net.post_json(MC_LOGIN_URL, {
        "identityToken": f"XBL3.0 x={uhs};{xsts_token}",
    })
    if status != 200 or "access_token" not in mc:
        raise RuntimeError("Minecraft 服务认证失败，请确认该账号已购买 Minecraft: Java 版")

    mc_token = mc["access_token"]
    status, profile = net.get_json_auth(MC_PROFILE_URL, mc_token)
    if status != 200 or "id" not in profile:
        raise RuntimeError("该微软账号下没有 Minecraft: Java 版档案")

    return {
        "id": f"ms-{profile['id']}",
        "type": "microsoft",
        "name": profile["name"],
        "uuid": dashed_uuid(profile["id"]),
        "access_token": mc_token,
        "refresh_token": refresh,
        "expires_at": int(time.time()) + expires_in,
        "xuid": (profile.get("xuid") or ""),
        "user_type": "msa",
    }


def ms_refresh(account: dict, client_id: str) -> dict:
    if not account.get("refresh_token"):
        raise RuntimeError("登录状态已失效，请重新登录微软账号")
    status, data = net.post_form(TOKEN_URL, {
        "grant_type": "refresh_token",
        "client_id": client_id,
        "refresh_token": account["refresh_token"],
        "scope": SCOPE,
    })
    if status != 200 or "access_token" not in data:
        raise RuntimeError("刷新微软登录失败，请重新登录")
    fresh = _ms_finish_tokens(data)
    fresh["id"] = account["id"]
    return fresh


def ensure_valid(account: dict, client_id: str) -> dict:
    """微软账号 token 过期则自动刷新。"""
    if account.get("type") != "microsoft":
        return account
    if account.get("expires_at", 0) > time.time() + 60 and account.get("access_token"):
        return account
    return ms_refresh(account, client_id)


def verification_hint(uri: str) -> str:
    return uri.replace("https://", "").replace("http://", "").strip("/")


def quote(url: str) -> str:
    return urllib.parse.quote(url, safe=":/?=&")