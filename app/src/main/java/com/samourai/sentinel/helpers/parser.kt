package com.samourai.sentinel.helpers

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONException
import timber.log.Timber
import java.io.IOException
import java.io.StringReader
import java.lang.reflect.Type


// #555: same mode as the deprecated GsonBuilder.setLenient(). Local
// pairing payloads and the app's own stores stay on Strictness.LENIENT.
// fromJson uses JsonReader's default nesting limit (255 since Gson 2.12):
// a deeper document throws JsonSyntaxException, which fromJSON catches.
// Dojo replies use [fromUntrustedJson] instead (#575).
val gson: Gson = GsonBuilder()
        .setStrictness(Strictness.LENIENT)
        .create()

/**
 * #575: the strict variant for Gson-parsed network input. Values are read
 * with this instance's adapters on a [JsonReader] that is itself
 * [Strictness.STRICT] (Gson.fromJson(JsonReader) would replace the
 * reader's strictness with the instance's).
 */
val strictGson: Gson = GsonBuilder()
        .setStrictness(Strictness.STRICT)
        .create()

fun Any.toJSON(): String? {
    return try {
        Gson().toJson(this)
    } catch (Ex: Exception) {
        null
    }
}


inline fun <reified T> fromJSON(payload: String, type: Type? = null): T? {
    return try {
        return if (type != null) {
            gson.fromJson<T>(payload, type)
        } else {
            gson.fromJson(payload, T::class.java)
        }
    } catch (Ex: Exception) {
        // Gson puts the rejected value in the message (a zpub, a payload).
        // The class name does not. Release CrashReportingTree drops a line
        // with no throwable, so this stays off release logcat and error_dump.
        Timber.e("fromJSON %s", Ex.javaClass.simpleName)
        null
    }
}

/**
 * #575: Gson for untrusted network JSON (Dojo `/wallet`, `/txs`, the
 * websocket `utx` frame). Null unless [payload] is one strict RFC 8259
 * value of type [T].
 *
 * The text first passes [SafeJson.screen] (iterative: size, depth
 * [SafeJson.MAX_JSON_DEPTH], value count, strict syntax), so Gson never
 * sees a document deeper than that or with more values than [maxValues];
 * a flat list of empty objects cannot build millions of model objects.
 * Gson then reads it in [Strictness.STRICT] with the same nesting limit.
 *
 * Only parse failures are caught: [UnsafeJsonException] from the screen,
 * [JsonParseException] and [IOException] (MalformedJsonException) from
 * Gson, and the [IllegalStateException] / [NumberFormatException] a type
 * adapter throws on a wrong token. The [StackOverflowError] catch is a
 * backstop only, as in [SafeJson.parseObject].
 */
inline fun <reified T> fromUntrustedJson(
    payload: String,
    maxChars: Int = SafeJson.MAX_JSON_BYTES,
    maxValues: Int = SafeJson.MAX_JSON_VALUES,
): T? = readUntrustedJson(payload, object : TypeToken<T>() {}.type, maxChars, maxValues)

fun <T> readUntrustedJson(
    payload: String,
    type: Type,
    maxChars: Int = SafeJson.MAX_JSON_BYTES,
    maxValues: Int = SafeJson.MAX_JSON_VALUES,
): T? {
    try {
        val body = SafeJson.screen(payload, JsonSource.NETWORK, maxChars, maxValues)
        val reader = JsonReader(StringReader(body)).apply {
            strictness = Strictness.STRICT
            nestingLimit = SafeJson.MAX_JSON_DEPTH
        }
        @Suppress("UNCHECKED_CAST")
        val adapter = strictGson.getAdapter(TypeToken.get(type)) as com.google.gson.TypeAdapter<T>
        val value = adapter.read(reader)
        return if (reader.peek() == JsonToken.END_DOCUMENT) value else null
    } catch (e: JSONException) {
        untrustedJsonRefused(e)
    } catch (e: JsonParseException) {
        untrustedJsonRefused(e)
    } catch (e: IOException) {
        untrustedJsonRefused(e)
    } catch (e: IllegalStateException) {
        untrustedJsonRefused(e)
    } catch (e: NumberFormatException) {
        untrustedJsonRefused(e)
    } catch (overflow: StackOverflowError) {
        untrustedJsonRefused(overflow)
    }
    return null
}

private fun untrustedJsonRefused(e: Throwable) {
    // Class name only: Gson and the screen can quote the rejected text.
    Timber.e("fromUntrustedJson %s", e.javaClass.simpleName)
}
