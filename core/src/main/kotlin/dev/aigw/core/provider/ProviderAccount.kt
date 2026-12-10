package dev.aigw.core.provider

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 账号池里的统一账号。
 *
 * 各 provider 的凭证差异全部封在 [secret]（provider 私有的 JSON 串）里，
 * 账号池只关心 [providerId]/[uid] 与展示用的 [nickname]，因此新增供应商不必改账号池。
 */
data class ProviderAccount(
    val providerId: String,
    val uid: String,
    val nickname: String,
    /** provider 私有凭证 JSON（TraeAccount / LoomyAccount / … 序列化后原样保存）。 */
    val secret: String,
    /**
     * 登录手机号，仅用于在账号卡片上区分同供应商的多个账号。
     *
     * 各 provider 的取法不同（Loomy 直接在凭证里、CodeBuddy 从 accessToken 的 JWT 里解），
     * 拿不到时为空串——展示层回退到 [nickname] / [uid]，不影响任何鉴权逻辑。
     */
    val phone: String = "",
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("providerId", providerId)
        addProperty("uid", uid)
        addProperty("nickname", nickname)
        addProperty("secret", secret)
        if (phone.isNotEmpty()) addProperty("phone", phone)
    }

    companion object {
        fun parse(raw: String): ProviderAccount? {
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            val providerId = obj.get("providerId")?.asString.orEmpty()
            val uid = obj.get("uid")?.asString.orEmpty()
            if (providerId.isEmpty() || uid.isEmpty()) return null
            return ProviderAccount(
                providerId = providerId,
                uid = uid,
                nickname = obj.get("nickname")?.asString.orEmpty(),
                secret = obj.get("secret")?.asString.orEmpty(),
                phone = obj.get("phone")?.asString.orEmpty(),
            )
        }
    }
}
