package dev.t4xsuite.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AiVaultConfig(
    val profiles: List<AiProfile> = emptyList(),
    val activeSelection: AiSelection? = null,
    val redactSecrets: Boolean = true,
    val stripNoiseHeaders: Boolean = true,
    val smartJunkFilter: Boolean = true,
)

/** Stores AI credentials only as AES-GCM ciphertext wrapped by a non-exportable Keystore key. */
class AiVault(context: Context) {
    private val app = context.applicationContext
    private val directory get() = File(app.filesDir, "t4x_ai")
    private val configFile get() = File(directory, "profiles.enc")
    private val agentFile get() = File(directory, "agent.md")
    private val alias = "t4xsuite.ai.storage.v1"
    private val gson = Gson()

    @Synchronized
    fun loadConfig(): AiVaultConfig {
        if (!configFile.isFile) return AiVaultConfig()
        if (configFile.length() > MAX_CONFIG_BYTES + 64) throw IOException("AI profile store is too large")
        val plain = decrypt(configFile.readBytes())
        if (plain.size > MAX_CONFIG_BYTES) throw IOException("AI profile store is too large")
        val root = JsonParser.parseString(String(plain, StandardCharsets.UTF_8)).asJsonObject
        val storedProfiles = root.getAsJsonArray("profiles")
        if (storedProfiles != null && storedProfiles.size() > MAX_PROFILES) throw IOException("Too many AI profiles")
        val profiles = storedProfiles?.map { item ->
            val obj = item.asJsonObject
            val protocol = runCatching { AiProtocol.valueOf(obj.get("protocol").asString) }.getOrElse { throw IOException("Invalid AI profile protocol") }
            val modelsJson = obj.getAsJsonArray("models") ?: throw IOException("Invalid AI profile models")
            if (modelsJson.size() > MAX_MODELS) throw IOException("Too many AI models")
            val models = modelsJson.map { modelElement ->
                val model = modelElement.asJsonObject
                AiModelSpec(
                    id = requiredString(model, "id", 512),
                    label = optionalString(model, "label", 512),
                    contextWindow = model.get("contextWindow")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt?.coerceIn(1, 10_000_000) ?: 128_000,
                )
            }
            AiProfile(
                id = requiredString(obj, "id", 128),
                name = requiredString(obj, "name", 256),
                protocol = protocol,
                baseUrl = optionalString(obj, "baseUrl", 2048).ifBlank { defaultAiBaseUrl(protocol) },
                apiKey = optionalString(obj, "apiKey", 4096),
                models = models,
                allowInsecureHttp = obj.get("allowInsecureHttp")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
            )
        } ?: emptyList()
        val active = root.getAsJsonObject("activeSelection")?.let { selection ->
            AiSelection(requiredString(selection, "profileId", 128), requiredString(selection, "modelId", 512))
        }
        return AiVaultConfig(
            profiles = profiles,
            activeSelection = active,
            redactSecrets = root.get("redactSecrets")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true,
            stripNoiseHeaders = root.get("stripNoiseHeaders")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true,
            smartJunkFilter = root.get("smartJunkFilter")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true,
        )
    }

    @Synchronized
    fun saveConfig(config: AiVaultConfig) {
        require(config.profiles.size <= MAX_PROFILES) { "Too many AI profiles" }
        require(config.profiles.all { it.models.size <= MAX_MODELS }) { "Too many AI models" }
        require(config.profiles.all { it.apiKey.length <= 4096 && it.baseUrl.length <= 2048 }) { "AI profile field is too large" }
        require(config.profiles.all { profile ->
            profile.id.length <= 128 && profile.name.length <= 256 && profile.models.all {
                it.id.length <= 512 && it.label.length <= 512 && it.contextWindow in 1..10_000_000
            }
        }) { "Invalid AI profile field" }
        require(config.activeSelection?.let { it.profileId.length <= 128 && it.modelId.length <= 512 } != false) { "Invalid AI selection" }
        val json = gson.toJson(config)
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_CONFIG_BYTES) { "AI profile store is too large" }
        directory.mkdirs()
        atomicWrite(configFile, encrypt(bytes))
    }

    @Synchronized
    fun loadAgentMd(): String {
        if (!agentFile.isFile) return ""
        if (agentFile.length() > MAX_AGENT_BYTES) throw IOException("Agent instructions are too large")
        val bytes = agentFile.readBytes()
        if (bytes.size > MAX_AGENT_BYTES) throw IOException("Agent instructions are too large")
        return String(bytes, StandardCharsets.UTF_8)
    }

    @Synchronized
    fun saveAgentMd(text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_AGENT_BYTES) { "Agent instructions must be at most 32 KiB" }
        directory.mkdirs()
        atomicWrite(agentFile, bytes)
    }

    @Synchronized
    fun clearAgentMd() {
        if (agentFile.exists() && !agentFile.delete()) throw IOException("Unable to remove agent instructions")
    }

    @Synchronized
    fun loadBundledAppMd(): String = app.assets.open("ai/app.md").use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_AGENT_BYTES) throw IOException("Bundled AI guide is too large")
            output.write(buffer, 0, count)
        }
        String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val encrypted = cipher.doFinal(plain)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(cipher.iv.size)
            out.write(cipher.iv)
            out.writeInt(encrypted.size)
            out.write(encrypted)
        } }.toByteArray()
    }

    private fun decrypt(encoded: ByteArray): ByteArray {
        if (encoded.size !in 24..(MAX_CONFIG_BYTES + 64)) throw IOException("Invalid AI profile store")
        return DataInputStream(ByteArrayInputStream(encoded)).use { input ->
            val ivSize = input.readInt().takeIf { it in 12..16 } ?: throw IOException("Invalid AI profile store")
            val iv = ByteArray(ivSize).also(input::readFully)
            val encryptedSize = input.readInt().takeIf { it in 1..(MAX_CONFIG_BYTES + 16) } ?: throw IOException("Invalid AI profile store")
            val encrypted = ByteArray(encryptedSize).also(input::readFully)
            if (input.read() != -1) throw IOException("Invalid AI profile store")
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, iv))
                doFinal(encrypted)
            }
        }
    }

    private fun encryptionKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temp = File(directory, target.name + ".tmp")
        FileOutputStream(temp).use { stream -> stream.write(bytes); stream.fd.sync() }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IOException("Unable to securely save AI configuration")
            }
        }
    }

    private fun requiredString(obj: JsonObject, name: String, maxChars: Int): String {
        val value = obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString ?: throw IOException("Invalid AI profile field")
        if (value.length > maxChars) throw IOException("AI profile field is too large")
        return value
    }

    private fun optionalString(obj: JsonObject, name: String, maxChars: Int): String {
        val value = obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (value.length > maxChars) throw IOException("AI profile field is too large")
        return value
    }

    companion object {
        private const val MAX_CONFIG_BYTES = 1_048_576
        private const val MAX_AGENT_BYTES = 32 * 1024
        private const val MAX_PROFILES = 30
        private const val MAX_MODELS = 100
    }
}
