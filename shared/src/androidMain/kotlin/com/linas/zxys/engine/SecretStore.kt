package com.linas.zxys.engine

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 密码、Token 的存取：只用 EncryptedSharedPreferences（API 23+）持久化。
 * 绝不写明文/Base64 文件：API 21/22 或钥匙串不可用时，秘密只保留在本进程内存里
 *（本次运行有效，重启后需重新输入），并通过 [persistenceUnavailable]/[lastError]
 * 让 UI 明确提示“本机不支持加密存储”。
 * 旧版本留下的 filesDir/secrets.json（Base64 混淆的 fallback）：加密存储可用时
 * 迁移进加密 prefs 后删除；不可用时只读不写，delete/save 会把对应条目从里面移除。
 * 加密 prefs、内存缓存都是进程级共享（多个实例不重复初始化 Keystore）。
 * 删台/删连接时调用方要一起调 delete。
 */
class SecretStore(context: Context) {
    private val appContext = context.applicationContext

    /**
     * 钥匙串失效标记：API 23+ 但 EncryptedSharedPreferences 建不出/读不出/曾被重建时为 true。
     * 这时 load() 返回 null 不是“没存过密码”，而是“密码丢了、需重新保存”；
     * UI 侧（音乐台/云盘登录失败文案）用它区分，别静默当空密码。
     */
    val keystoreBroken: Boolean
        get() {
            SecretShared.prefs(appContext)
            return SecretShared.broken
        }

    /** 本机不能加密持久化（API < 23 或钥匙串坏了）：秘密只在内存里保留到进程结束。 */
    val persistenceUnavailable: Boolean
        get() = SecretShared.prefs(appContext) == null

    /** 最近一次保存失败的说明（给 UI 显示）；null = 没出错。 */
    val lastError: String?
        get() = SecretShared.lastError

    private val encryptedPrefs: SharedPreferences?
        get() = SecretShared.prefs(appContext)

    /** 保存；返回 true 表示已加密持久化，false 表示只存在内存里（重启后需重新输入）。 */
    fun save(key: String, value: String): Boolean {
        SecretShared.memory[key] = value
        val prefs = encryptedPrefs
        var persisted = false
        if (prefs != null) {
            persisted = try {
                prefs.edit().putString(key, value).apply()
                true
            } catch (e: Exception) {
                SecretShared.markBroken("钥匙串写入失败", e)
                false
            }
        }
        if (persisted) {
            SecretShared.lastError = null
        } else {
            SecretShared.lastError = NO_SECURE_STORAGE
            Log.w("SecretStore", NO_SECURE_STORAGE)
        }
        // 旧的明文 fallback 里如果还有这个 key，去掉（不再往里写任何东西）。
        SecretShared.removeLegacy(appContext, key)
        return persisted
    }

    fun load(key: String): String? {
        SecretShared.memory[key]?.let { return it }
        val prefs = encryptedPrefs
        if (prefs != null) {
            try {
                val v = prefs.getString(key, null)
                if (v != null) {
                    SecretShared.memory[key] = v
                    return v
                }
            } catch (e: Exception) {
                // 钥匙串读不出（比如备份恢复后主密钥丢了）：不是空密码，标记出来让 UI 提示重存。
                SecretShared.markBroken("钥匙串读取失败", e)
            }
        }
        // 旧版本 fallback 文件（只读，供迁移/老设备兼容）。
        val legacy = SecretShared.readLegacy(appContext)[key]?.let { SecretShared.deobfuscate(it) }
        if (!legacy.isNullOrEmpty()) {
            SecretShared.memory[key] = legacy
            return legacy
        }
        return null
    }

    fun delete(key: String) {
        SecretShared.memory.remove(key)
        val prefs = encryptedPrefs
        if (prefs != null) {
            try {
                prefs.edit().remove(key).apply()
            } catch (_: Exception) {
            }
        }
        SecretShared.removeLegacy(appContext, key)
    }

    companion object {
        const val NO_SECURE_STORAGE = "本机不支持加密存储，密码只在本次运行有效，重启后需重新输入"
    }
}

/** 进程级共享状态：加密 prefs 只初始化一次，内存缓存跨实例共享。 */
private object SecretShared {
    private const val PREFS_NAME = "zxys_secrets"
    private const val LEGACY_FILE = "secrets.json"

    @Volatile var broken: Boolean = false
    @Volatile var lastError: String? = null
    val memory = ConcurrentHashMap<String, String>()

    private var initialized = false
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun prefs(ctx: Context): SharedPreferences? {
        if (!initialized) {
            initialized = true
            prefs = createPrefs(ctx)
            prefs?.let { migrateLegacy(ctx, it) }
        }
        return prefs
    }

    fun markBroken(what: String, e: Exception) {
        broken = true
        Log.w("SecretStore", "$what，密码需重新保存", e)
    }

    private fun buildPrefs(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun createPrefs(ctx: Context): SharedPreferences? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            buildPrefs(ctx)
        } catch (e: Exception) {
            // 常见原因：备份恢复后 prefs 文件在、主密钥不在。旧内容已无法解密，
            // 删掉这个 prefs 文件重建一次，之后新保存的秘密还能正常加密持久化。
            markBroken("钥匙串失效", e)
            try {
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
                File(File(ctx.applicationInfo.dataDir, "shared_prefs"), "$PREFS_NAME.xml").delete()
                buildPrefs(ctx)
            } catch (e2: Exception) {
                Log.w("SecretStore", "重建加密存储失败，秘密只保存在内存里", e2)
                null
            }
        }
    }

    private fun legacyFile(ctx: Context) = File(ctx.filesDir, LEGACY_FILE)

    fun readLegacy(ctx: Context): MutableMap<String, String> {
        val file = legacyFile(ctx)
        if (!file.exists()) return mutableMapOf()
        return try {
            val obj = JSONObject(file.readText())
            val map = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k)
            }
            map
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    /** 只用于从旧 fallback 文件里删条目：剩下为空就删文件。不会新增任何明文。 */
    @Synchronized
    fun removeLegacy(ctx: Context, key: String) {
        val file = legacyFile(ctx)
        if (!file.exists()) return
        val map = readLegacy(ctx)
        if (map.remove(key) == null) return
        try {
            if (map.isEmpty()) {
                file.delete()
            } else {
                val obj = JSONObject()
                map.forEach { (k, v) -> obj.put(k, v) }
                val tmp = File(file.parentFile, "$LEGACY_FILE.tmp")
                tmp.writeText(obj.toString())
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun migrateLegacy(ctx: Context, p: SharedPreferences) {
        val file = legacyFile(ctx)
        if (!file.exists()) return
        try {
            val map = readLegacy(ctx)
            val editor = p.edit()
            map.forEach { (k, v) ->
                val plain = deobfuscate(v)
                if (plain.isNotEmpty() && !p.contains(k)) editor.putString(k, plain)
            }
            if (editor.commit()) file.delete()
        } catch (e: Exception) {
            Log.w("SecretStore", "迁移旧秘密文件失败", e)
        }
    }

    fun deobfuscate(v: String): String = try {
        String(Base64.decode(v, Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Exception) {
        ""
    }
}

/** 音乐台密码的 key；云盘秘密的 key。 */
fun musicSecretKey(stationId: String) = "music:$stationId"
fun cloudSecretKey(connectionId: String) = "cloud:$connectionId"
