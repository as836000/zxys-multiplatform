package com.linas.zxys.engine

import com.linas.zxys.platform.SecureStore

/** SecureStore actual：委托旧版 SecretStore（EncryptedSharedPreferences "zxys_secrets"，API 23+；不可用时只留内存）。 */
class AndroidSecureStore : SecureStore {
    private val store by lazy { SecretStore(ZxysAndroid.appContext) }
    override fun get(key: String): String? = store.load(key)
    override fun put(key: String, value: String) { store.save(key, value) }
    override fun remove(key: String) { store.delete(key) }
    /** 本机不能加密持久化（钥匙串坏了）：UI 提示用。 */
    val persistenceUnavailable: Boolean get() = store.persistenceUnavailable
}
