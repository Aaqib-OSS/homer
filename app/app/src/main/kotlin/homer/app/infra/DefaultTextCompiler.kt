package homer.app.infra

import homer.app.models.templatePlaceholderPattern

/**
 * The distinct `{{NAME}}` names [template] refers to. Rendering leaves an unknown name as its
 * literal text, so a caller that must resolve every name — a lock key, whose literal would be
 * shared by every run — checks these against its env instead of inspecting the rendered output.
 */
internal fun placeholderNames(template: String): Set<String> =
    templatePlaceholderPattern.findAll(template).mapTo(linkedSetOf()) { it.groupValues[1] }

/**
 * Replaces an agent template's `{{NAME}}` placeholders from the run's arguments. The `Default`
 * prefix is the pre-inline implementation name kept as the class name — no `TextCompiler`
 * interface survives to contrast it with, and a rename would churn every caller for nothing.
 */
class DefaultTextCompiler {
    fun replaceArguments(
        template: String,
        arguments: Map<String, String>,
    ): String = templatePlaceholderPattern.replace(template) { match -> arguments[match.groupValues[1]] ?: match.value }
}
