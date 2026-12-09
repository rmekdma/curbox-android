package neth.iecal.curbox.debug

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.GsonSerializer
import java.io.ByteArrayInputStream
import java.lang.reflect.Modifier

/** Raised when a patch must not be written. [message] is returned to the shell caller. */
class TestSettingsPatchRejected(message: String) : Exception(message)

/**
 * Pure patch step of the debug settings seam.
 *
 * Contract: [apply] replaces whole top-level [Settings] fields with the patch values and returns
 * the result of the production read path, so normalization and plugin migration match what
 * the accessibility service sees when it reads the file. Throws [TestSettingsPatchRejected]
 * and never returns a partially applied value.
 */
object TestSettingsPatch {
    /** Names Gson uses for [Settings] fields. Reflection, because null or default fields may be absent from a JSON tree. */
    private val knownFields: Set<String> by lazy {
        Settings::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.getAnnotation(SerializedName::class.java)?.value ?: it.name }
            .toSet()
    }

    suspend fun apply(gson: Gson, current: Settings, patchJson: String): Settings {
        val patch = try {
            JsonParser.parseString(patchJson)
        } catch (e: Exception) {
            throw TestSettingsPatchRejected("malformed patch json: ${e.message}")
        }
        if (!patch.isJsonObject) throw TestSettingsPatchRejected("patch must be a json object")
        val patchObject = patch.asJsonObject
        if (patchObject.size() == 0) throw TestSettingsPatchRejected("patch is empty")
        val unknown = patchObject.keySet().filterNot { it in knownFields }
        if (unknown.isNotEmpty()) throw TestSettingsPatchRejected("unknown settings fields: $unknown")

        val merged: JsonObject = gson.toJsonTree(current).asJsonObject
        patchObject.entrySet().forEach { (key, value) -> merged.add(key, value) }

        // The sentinel identity distinguishes "parsed" from the serializer's silent fallback to its default.
        val sentinel = Settings()
        val result = try {
            GsonSerializer(gson, Settings::class.java, sentinel)
                .readFrom(ByteArrayInputStream(gson.toJson(merged).toByteArray()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TestSettingsPatchRejected("production read path failed: ${e.message}")
        }
        if (result === sentinel) throw TestSettingsPatchRejected("production read path rejected the merged settings")
        return result
    }
}
