package mcp4k.client

import io.github.optimumcode.json.schema.ErrorCollector
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.SchemaType
import io.github.optimumcode.json.schema.ValidationError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** 校验一个值；返回 null 表示通过，否则为错误描述。 */
fun interface JsonSchemaValidator {
    fun validate(value: JsonElement): String?
}

/** 编译 JSON Schema；schema 无法使用时抛出异常。 */
fun interface JsonSchemaCompiler {
    fun compile(schema: JsonObject): JsonSchemaValidator
}

/** 默认实现；未声明 `$schema` 时按 2020-12 处理。 */
object DefaultJsonSchemaCompiler : JsonSchemaCompiler {
    override fun compile(schema: JsonObject): JsonSchemaValidator {
        val compiled = JsonSchema.fromJsonElement(schema, SchemaType.DRAFT_2020_12)
        return JsonSchemaValidator { value ->
            val errors = mutableListOf<ValidationError>()
            if (compiled.validate(value, ErrorCollector { errors += it })) null
            else errors.joinToString("; ") { "${it.objectPath}: ${it.message}" }.ifEmpty { "value does not match the schema" }
        }
    }
}
