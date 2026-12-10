package com.agelapse.app.ui

import java.io.File
import java.util.UUID

sealed interface PrivateBatchStepResult {
    data class CaptureNext(
        val outputFile: File,
        val shotNumber: Int,
        val targetCount: Int
    ) : PrivateBatchStepResult

    data class ReadyToCommit(
        val projectId: String,
        val files: List<File>,
        val batchDir: File
    ) : PrivateBatchStepResult

    data object Cancelled : PrivateBatchStepResult
}

internal class PrivateCameraBatchController(
    private val cacheRootDir: File
) {
    private data class ActiveSession(
        val projectId: String,
        val targetCount: Int,
        val batchDir: File,
        val capturedFiles: MutableList<File> = mutableListOf(),
        var pendingShotFile: File? = null
    )

    private var session: ActiveSession? = null

    fun start(projectId: String, targetCount: Int): PrivateBatchStepResult.CaptureNext {
        cancelAndCleanup()
        val safeTarget = targetCount.coerceIn(1, 10)
        val batchDir = File(cacheRootDir, "private_batch/${UUID.randomUUID()}").apply { mkdirs() }
        val firstFile = File(batchDir, "shot_1.jpg")
        session = ActiveSession(
            projectId = projectId,
            targetCount = safeTarget,
            batchDir = batchDir,
            pendingShotFile = firstFile
        )
        return PrivateBatchStepResult.CaptureNext(
            outputFile = firstFile,
            shotNumber = 1,
            targetCount = safeTarget
        )
    }

    fun onShotResult(saved: Boolean): PrivateBatchStepResult {
        val current = session ?: return PrivateBatchStepResult.Cancelled
        val pending = current.pendingShotFile
        current.pendingShotFile = null

        val valid = saved && pending != null && pending.exists() && pending.length() > 0L
        if (!valid) {
            pending?.let { runCatching { it.delete() } }
            session = null
            return if (current.capturedFiles.isNotEmpty()) {
                PrivateBatchStepResult.ReadyToCommit(
                    projectId = current.projectId,
                    files = current.capturedFiles.toList(),
                    batchDir = current.batchDir
                )
            } else {
                runCatching { current.batchDir.deleteRecursively() }
                PrivateBatchStepResult.Cancelled
            }
        }

        current.capturedFiles.add(pending!!)
        if (current.capturedFiles.size >= current.targetCount) {
            session = null
            return PrivateBatchStepResult.ReadyToCommit(
                projectId = current.projectId,
                files = current.capturedFiles.toList(),
                batchDir = current.batchDir
            )
        }

        val nextNumber = current.capturedFiles.size + 1
        val nextFile = File(current.batchDir, "shot_$nextNumber.jpg")
        current.pendingShotFile = nextFile
        return PrivateBatchStepResult.CaptureNext(
            outputFile = nextFile,
            shotNumber = nextNumber,
            targetCount = current.targetCount
        )
    }

    fun cancelAndCleanup() {
        val prev = session ?: return
        session = null
        runCatching { prev.batchDir.deleteRecursively() }
    }
}
