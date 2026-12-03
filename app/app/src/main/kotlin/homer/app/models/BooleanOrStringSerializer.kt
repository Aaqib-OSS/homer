package homer.app.models

import com.charleskorn.kaml.YamlInput
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * A field written as a JSON/YAML boolean or as a string, held as that scalar's string form
 * (`false` → `"false"`). Its CONTEXTUAL descriptor stops kaml pre-validating the two shapes.
 */
internal object BooleanOrStringSerializer : KSerializer<String> {
    @OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
    override val descriptor: SerialDescriptor =
        buildSerialDescriptor("homer.app.models.BooleanOrStringSerializer", SerialKind.CONTEXTUAL)

    override fun serialize(
        encoder: Encoder,
        value: String,
    ) = encoder.encodeString(value)

    override fun deserialize(decoder: Decoder): String =
        when (decoder) {
            is JsonDecoder -> fromJson(decoder.decodeJsonElement())
            is YamlInput -> fromYaml(decoder.node)
            else -> decoder.decodeString()
        }

    private fun fromJson(element: JsonElement): String =
        (element as? JsonPrimitive)
            ?.takeUnless { it is JsonNull }
            ?.content
            ?: throw SerializationException("Expected a boolean or a string")

    private fun fromYaml(node: YamlNode): String =
        (node as? YamlScalar)?.content
            ?: throw SerializationException("Expected a boolean or a string")
}
