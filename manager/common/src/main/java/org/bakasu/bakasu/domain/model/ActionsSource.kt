package org.bakasu.bakasu.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

val actionsEvents = listOf("push", "workflow_dispatch", "schedule", "workflow_run", "repository_dispatch")
val unsupportedActionsEvents = setOf("pull_request", "pull_request_target", "release")
fun defaultActionsEvents() = setOf("push", "workflow_dispatch", "schedule")

@Serializable
data class ActionsSource(
    val mode: String = "default",
    val repo: String = "",
    val workflow: String = "",
    val ref: String = "",
    val artifact: String = "",
    val inner: String = "",
    val events: Set<String> = defaultActionsEvents(),
    val fallback: Boolean = true,
) {
    fun sameStream(other: ActionsSource) = mode == other.mode && repo.equals(other.repo, true) && workflow == other.workflow && ref == other.ref && artifact == other.artifact && inner == other.inner
    fun validate() {
        require(mode in setOf("default", "actions", "disabled"))
        if (mode != "actions") return
        require(repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) && repo.split('/').none { it == "." || it == ".." }) { "Use owner/repository" }
        require(workflow.matches(Regex("[A-Za-z0-9_.-]+")) && workflow !in setOf(".", "..")) { "Enter workflow filename or ID" }
        require(ref.isNotBlank() && ref.length <= 256 && artifact.isNotBlank() && artifact.length <= 256 && inner.length <= 256) { "Reference and artifact pattern are required" }
        require(events.isNotEmpty() && events.none { it in unsupportedActionsEvents } && events.all { it.matches(Regex("[a-z_]+")) }) { "Select at least one event" }
    }
}

@Serializable
data class ActionsArtifact(
    val source: ActionsSource,
    val workflowId: Long,
    val runId: Long,
    val run: Long,
    val attempt: Int,
    val id: Long,
    val name: String,
    val sha: String,
    val digest: String,
    val event: String,
    @SerialName("public") val publicRepo: Boolean,
    val repositoryId: Long,
    val createdAt: String,
    val title: String = "",
)
