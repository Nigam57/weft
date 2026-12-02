package dev.weft.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier

/** Entry point KSP discovers through `META-INF/services`. */
public class WeftProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        WeftProcessor(environment.codeGenerator, environment.logger)
}

/**
 * Generates a `WeftSchema` for every declaration annotated with `@SyncSchema`.
 *
 * The processor only reads Room entities; it never generates Room entities or DAOs. Its output
 * is plain data consumed at runtime, so it does not depend on Room's own processor running
 * before or after it, which is what keeps it reliable across multiplatform targets.
 *
 * For an `expect object` it generates the matching `actual object` (once per target, the way
 * Room generates database constructors). For any other declaration `Foo` it generates
 * `object Foo_WeftSchema`.
 */
internal class WeftProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    private val generated = HashSet<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val deferred = ArrayList<KSAnnotated>()
        for (symbol in resolver.getSymbolsWithAnnotation(SYNC_SCHEMA)) {
            val declaration = symbol as? KSClassDeclaration ?: continue
            val name = declaration.qualifiedName?.asString() ?: continue
            if (name in generated) continue
            val annotation = declaration.annotation(SYNC_SCHEMA) ?: continue
            val entityTypes = (annotation.argument("entities") as? List<*>).orEmpty().filterIsInstance<KSType>()
            if (entityTypes.any { it.isError }) {
                deferred += declaration // an entity may itself be generated in a later round
                continue
            }
            if (entityTypes.isEmpty()) logger.error("@SyncSchema needs at least one entity", declaration)
            val tables = entityTypes.mapNotNull { type -> (type.declaration as? KSClassDeclaration)?.let(::describe) }
            if (tables.size != entityTypes.size) continue
            reportDuplicates(tables, declaration)
            write(declaration, tables, entityTypes.mapNotNull { it.declaration.containingFile })
            generated += name
        }
        return deferred
    }

    private class Column(val name: String, val kind: String)
    private class Table(val table: String, val primaryKey: String, val collection: String, val deletePolicy: String, val columns: List<Column>)

    private fun describe(entity: KSClassDeclaration): Table? {
        val syncable = entity.annotation(SYNCABLE)
        if (syncable == null) {
            logger.error("${entity.simpleName.asString()} is listed in @SyncSchema but is not annotated with @Syncable", entity)
            return null
        }
        val roomEntity = ROOM_PACKAGES.firstNotNullOfOrNull { entity.annotation("$it.Entity") }
        if (roomEntity == null) {
            logger.error("@Syncable class ${entity.simpleName.asString()} must also be a Room @Entity", entity)
            return null
        }
        val tableName = (roomEntity.argument("tableName") as? String).orEmpty().ifEmpty { entity.simpleName.asString() }
        val ignoredColumns = (roomEntity.argument("ignoredColumns") as? List<*>).orEmpty().map { it.toString() }.toSet()
        val entityKeys = (roomEntity.argument("primaryKeys") as? List<*>).orEmpty().map { it.toString() }

        var failed = false
        val keys = ArrayList<String>(entityKeys)
        val columns = ArrayList<Column>()
        for (property in entity.getAllProperties()) {
            if (!property.hasBackingField || Modifier.CONST in property.modifiers) continue
            if (property.hasAny(ROOM_PACKAGES.map { "$it.Ignore" })) continue
            if (property.hasAny(ROOM_PACKAGES.flatMap { listOf("$it.Embedded", "$it.Relation") })) {
                logger.error("Weft cannot sync @Embedded or @Relation properties; flatten '${property.simpleName.asString()}' or mark the class without @Syncable", property)
                failed = true
                continue
            }
            val columnInfo = ROOM_PACKAGES.firstNotNullOfOrNull { property.annotationAnywhere("$it.ColumnInfo") }
            val column = (columnInfo?.argument("name") as? String)?.takeIf { it.isNotEmpty() && it != INHERIT_FIELD_NAME } ?: property.simpleName.asString()
            if (column in ignoredColumns) continue
            if (ROOM_PACKAGES.any { property.annotationAnywhere("$it.PrimaryKey") != null }) {
                keys += column
                continue
            }
            if (column in entityKeys) continue
            if (property.annotationAnywhere(SYNC_IGNORE) != null) continue

            val type = property.type.resolve().declaration.qualifiedName?.asString()
            val kind = when {
                property.annotationAnywhere(SYNC_COUNTER) != null -> {
                    if (type != "kotlin.Long" && type != "kotlin.Int") {
                        logger.error("@SyncCounter needs a Long or Int column, but '${property.simpleName.asString()}' is $type", property)
                        failed = true
                    }
                    "Counter"
                }
                property.annotationAnywhere(SYNC_SET) != null -> {
                    if (type != "kotlin.String") {
                        logger.error("@SyncSet needs a String column holding SyncSets.encode(...) text, but '${property.simpleName.asString()}' is $type", property)
                        failed = true
                    }
                    "Set"
                }
                property.annotationAnywhere(SYNC_KEEP_CONFLICTS) != null -> "Conflict"
                property.annotationAnywhere(SYNC_TEXT) != null -> {
                    if (type != "kotlin.String") {
                        logger.error("@SyncText needs a String column, but '${property.simpleName.asString()}' is $type", property)
                        failed = true
                    }
                    "Text"
                }
                else -> "Field"
            }
            if (!isIdentifier(column)) {
                logger.error("Weft cannot sync column '$column': use letters, digits and underscores only", property)
                failed = true
            }
            columns += Column(column, kind)
        }
        if (keys.distinct().size != 1) {
            logger.error("@Syncable class ${entity.simpleName.asString()} needs exactly one primary-key column, found ${keys.distinct()}", entity)
            failed = true
        }
        if (!isIdentifier(tableName)) {
            logger.error("Weft cannot sync table '$tableName': use letters, digits and underscores only", entity)
            failed = true
        }
        if (failed) return null
        val collection = (syncable.argument("collection") as? String).orEmpty().ifEmpty { tableName }
        val deletePolicy = syncable.argument("deletePolicy")?.let(::enumEntryName) ?: "DeleteWins"
        return Table(tableName, keys.first(), collection, deletePolicy, columns)
    }

    private fun reportDuplicates(tables: List<Table>, node: KSNode) {
        tables.groupBy { it.table }.filterValues { it.size > 1 }.keys.forEach { logger.error("Table '$it' is listed twice in @SyncSchema", node) }
        tables.groupBy { it.collection }.filterValues { it.size > 1 }.keys.forEach { logger.error("Collection '$it' is used by two entities", node) }
    }

    private fun write(declaration: KSClassDeclaration, tables: List<Table>, entityFiles: List<com.google.devtools.ksp.symbol.KSFile>) {
        val packageName = declaration.packageName.asString()
        val isExpect = Modifier.EXPECT in declaration.modifiers
        if (isExpect && declaration.classKind != ClassKind.OBJECT) {
            logger.error("An expect declaration annotated with @SyncSchema must be an 'expect object'", declaration)
            return
        }
        val simpleName = declaration.simpleName.asString()
        val objectName = if (isExpect) simpleName else "${simpleName}_WeftSchema"
        val visibility = if (Modifier.INTERNAL in declaration.modifiers) "internal" else "public"
        val header = if (isExpect) "$visibility actual object $objectName" else "$visibility object $objectName"

        val source = buildString {
            appendLine("// Generated by the Weft KSP processor from @SyncSchema on $simpleName. Do not edit.")
            if (packageName.isNotEmpty()) appendLine("package $packageName")
            appendLine()
            appendLine("$header : dev.weft.room.WeftSchema {")
            appendLine("    override val tables: kotlin.collections.List<dev.weft.room.SyncTable> = kotlin.collections.listOf(")
            for (table in tables) {
                appendLine("        dev.weft.room.SyncTable(")
                appendLine("            table = ${literal(table.table)},")
                appendLine("            primaryKey = ${literal(table.primaryKey)},")
                appendLine("            collection = ${literal(table.collection)},")
                appendLine("            deletePolicy = dev.weft.core.DeletePolicy.${table.deletePolicy},")
                appendLine("            columns = kotlin.collections.listOf(")
                for (column in table.columns) {
                    appendLine("                dev.weft.room.SyncColumn(${literal(column.name)}, dev.weft.room.ColumnKind.${column.kind}),")
                }
                appendLine("            ),")
                appendLine("        ),")
            }
            appendLine("    )")
            appendLine("}")
        }
        val sources = (listOfNotNull(declaration.containingFile) + entityFiles).distinct().toTypedArray()
        codeGenerator.createNewFile(Dependencies(aggregating = true, *sources), packageName, objectName).use { it.write(source.toByteArray()) }
    }

    private fun KSAnnotated.annotation(qualifiedName: String): KSAnnotation? {
        val shortName = qualifiedName.substringAfterLast('.')
        return annotations.firstOrNull {
            it.shortName.asString() == shortName && it.annotationType.resolve().declaration.qualifiedName?.asString() == qualifiedName
        }
    }

    /** Looks on the property and, for constructor properties, on the constructor parameter too. */
    private fun KSPropertyDeclaration.annotationAnywhere(qualifiedName: String): KSAnnotation? {
        annotation(qualifiedName)?.let { return it }
        val owner = parentDeclaration as? KSClassDeclaration ?: return null
        val parameter = owner.primaryConstructor?.parameters?.firstOrNull { it.name?.asString() == simpleName.asString() }
        return parameter?.annotation(qualifiedName)
    }

    private fun KSPropertyDeclaration.hasAny(qualifiedNames: List<String>): Boolean = qualifiedNames.any { annotationAnywhere(it) != null }

    private fun KSAnnotation.argument(name: String): Any? = arguments.firstOrNull { it.name?.asString() == name }?.value

    /** KSP reports an enum argument as a type, a class declaration or text depending on version. */
    private fun enumEntryName(value: Any): String = when (value) {
        is KSType -> value.declaration.simpleName.asString()
        is KSClassDeclaration -> value.simpleName.asString()
        else -> value.toString().substringAfterLast('.')
    }

    private fun isIdentifier(name: String): Boolean =
        name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '_' } && !name[0].isDigit() && !name.startsWith("weft_")

    private fun literal(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

    private companion object {
        const val SYNC_SCHEMA = "dev.weft.room.SyncSchema"
        const val SYNCABLE = "dev.weft.room.Syncable"
        const val SYNC_COUNTER = "dev.weft.room.SyncCounter"
        const val SYNC_SET = "dev.weft.room.SyncSet"
        const val SYNC_TEXT = "dev.weft.room.SyncText"
        const val SYNC_KEEP_CONFLICTS = "dev.weft.room.SyncKeepConflicts"
        const val SYNC_IGNORE = "dev.weft.room.SyncIgnore"
        const val INHERIT_FIELD_NAME = "[field-name]"

        /** Room 3 and, for projects that have not migrated yet, Room 2. */
        val ROOM_PACKAGES = listOf("androidx.room3", "androidx.room")
    }
}
