package com.tsourcecode.wiki.lib.domain.backend

import com.tsourcecode.wiki.lib.domain.PlatformDeps
import com.tsourcecode.wiki.lib.domain.QuickStatus
import com.tsourcecode.wiki.lib.domain.QuickStatusController
import com.tsourcecode.wiki.lib.domain.sync.SyncStatusProvider
import com.tsourcecode.wiki.lib.domain.backend.api.SyncApiPayload
import com.tsourcecode.wiki.lib.domain.commitment.CommitResponse
import com.tsourcecode.wiki.lib.domain.commitment.FileStatusProvider
import com.tsourcecode.wiki.lib.domain.commitment.UnstagedResponse
import com.tsourcecode.wiki.lib.domain.documents.Document
import com.tsourcecode.wiki.lib.domain.hashing.DirHash
import com.tsourcecode.wiki.lib.domain.hashing.ElementHashProvider
import com.tsourcecode.wiki.lib.domain.hashing.FileHash
import com.tsourcecode.wiki.lib.domain.hashing.Hashable
import com.tsourcecode.wiki.lib.domain.project.Project
import com.tsourcecode.wiki.lib.domain.storage.KeyValueStorage
import com.tsourcecode.wiki.lib.domain.storage.StoredPrimitive
import com.tsourcecode.wiki.lib.domain.sync.Revision
import com.tsourcecode.wiki.lib.domain.util.Base64
import com.tsourcecode.wiki.lib.domain.util.CompositeLogger
import com.tsourcecode.wiki.lib.domain.util.CoroutineScopes
import com.tsourcecode.wiki.lib.domain.util.Logger
import com.tsourcecode.wiki.lib.domain.util.Threading
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder

internal const val REVISION_ZIP_REPOSITORY_DIR = "repo"

/**
 * Lenient on purpose: the backend adds response fields over time and an older
 * client must not break on the ones it does not know yet.
 */
private val json = Json { ignoreUnknownKeys = true }

class BackendController(
    private val platformDeps: PlatformDeps,
    private val quickStatusController: QuickStatusController,
    private val syncStatusProvider: SyncStatusProvider,
    private val elementHashProvider: ElementHashProvider,
    private val project: Project,
    private val currentRevisionInfoController: CurrentRevisionInfoController,
    private val backendApi: WikiBackendAPIs,
    private val threading: Threading,
    private val scopes: CoroutineScopes,
    private val keyValueStorage: KeyValueStorage,
    private val defaultLogger: Logger,
    private val fileStatusProvider: FileStatusProvider,
    private val conflictController: ConflictController,
) {
    private val mutex = Mutex(locked = false)
    private val dirRevisionStorage = StoredPrimitive.string("dir_revision", keyValueStorage)
    private var projectObserver: ((String?, File) -> Unit)? = null
    private val _refreshFlow = MutableStateFlow(false)
    val refreshFlow: StateFlow<Boolean> = _refreshFlow
    private val scope = scopes.worker
    private var dirRevision: String? = dirRevisionStorage.value
        set(value) {
            field = value
            dirRevisionStorage.value = field
        }

    fun observeProjectUpdates(observer: (String?, File) -> Unit) {
        projectObserver = observer
        if (project.repo.exists()) {
            observer(dirRevision, project.repo)
        }
    }

    init {
        pullOrSync("project init")
    }

    private fun needFullSync(): Boolean {
        if (!project.repo.exists()) {
            return true
        }
        return false
    }

    private data class SyncContext(
        val rollbackSpecs: RollbackSpecs,
        val fullSync: Boolean,
        val skipStaging: Boolean,
        val reason: String,
    )

    private fun loggerForSync(external: Logger? = null): Logger {
        return if (external != null) {
            CompositeLogger(defaultLogger, external)
        } else {
            defaultLogger
        }
    }

    private fun scheduleSync(syncContext: SyncContext, logger: Logger): SyncJob {
        val sync: Logger = logger.fork("-sync(#${Any().hashCode()}): ")
        val job = SyncJob(scope.async {
            sync.log { "sync started. Context: $syncContext" }
            sync.log { "waiting for previous sync to complete" }
            mutex.lock()
            sync.log { "sync lock acquired" }
            val result: Result<Unit> = try {
                doSync(syncContext, sync)
            } catch (e: Exception) {
                Result.failure(RuntimeException("sync got unexpected failure!", e))
            }
            sync.log { "sync lock released" }
            mutex.unlock()
            result
        })

        return job
    }

    private suspend fun doSync(syncContext: SyncContext, logger: Logger): Result<Unit> {
        _refreshFlow.compareAndSet(expect = false, update = true)
        quickStatusController.udpate(QuickStatus.SYNC, "waiting for previous sync to complete")
        val originCommit = currentRevisionInfoController.state.value?.toRevision() ?: emptyCommit()
        val syncStatusMutator = syncStatusProvider.beginSync(originCommit)
        val sync = CompositeLogger(
            logger,
            Logger { msg ->
                syncStatusMutator.appendLog("${project.name}: ${msg.trim()}")
            },
        )
        val conflictBeforeSync: Conflicts? = conflictController.state.value
        try {
            val localRevision: String? = currentRevisionInfoController.state.value?.revision
                ?.trimEnd('\n') // TODO: fix server-side
            val fullSync = syncContext.fullSync
            sync.log { "start! (fullSync: $fullSync local-rev: '$localRevision')" }

            quickStatusController.udpate(QuickStatus.SYNC, "calculating hashes")
            val files = if (fullSync) emptyList() else elementHashProvider.getHashes()
            if (!fullSync) {
                if (syncContext.skipStaging) {
                    sync.log { "staging skipped by sync context!" }
                } else if (localRevision != null) {
                    sync.log { "Staging" }
                    val filesWithoutRollbacks: List<FileHash> = files
                        .flatFilesList()
                        .filter {
                            val relPath: String = it.relativePath
                            syncContext.rollbackSpecs.files.none { f -> f.path == relPath }
                        }
                    if (!tryStageChanges(localRevision, filesWithoutRollbacks, sync)) {
                        val error = RuntimeException("Staging failed!")
                        syncStatusMutator.failSync(error)
                        return Result.failure(error)
                    }
                } else {
                    sync.log { "staging skipped! No revision provided" }
                }
            }

            quickStatusController.udpate(QuickStatus.SYNC, "syncing with backend")
            val lastRevisionSnapshot: RevisionSnapshot? = runCatching {
                requestLastRevisionSnapshot(files)
            }.getOrElse {
                quickStatusController.error(QuickStatus.SYNC, it)
                syncStatusMutator.failSync(it)
                return Result.failure(it)
            }
            lastRevisionSnapshot?.let { snapshot ->
                val serverRevision: String = snapshot.revision
                sync.log { "received server revision: '$serverRevision'" }
                val serverRevisionInfo: RevisionInfo = currentRevisionInfoController
                    .getRevisionInfo(serverRevision)
                    .getOrElse { error ->
                        quickStatusController.error(QuickStatus.SYNC, error)
                        syncStatusMutator.failSync(error)
                        return Result.failure(error)
                    }
                quickStatusController.udpate(QuickStatus.DECOMPRESS)
                val syncOutput = File(platformDeps.internalFiles, project.id + "/sync")
                val syncedFiles =
                    if (fullSync) File(syncOutput, REVISION_ZIP_REPOSITORY_DIR) else syncOutput
                Decompressor.decompress(
                    zipFile = snapshot.zipFile.absolutePath,
                    outputDir = syncOutput.absolutePath,
                    logger = { m: String ->
                        sync.log { "decompress: '$m'" }
                        quickStatusController.udpate(QuickStatus.DECOMPRESS, m)
                    })
                quickStatusController.udpate(QuickStatus.SYNC)
                if (fullSync) {
                    project.repo.deleteRecursively()
                    val result = syncedFiles.copyRecursively(project.repo, overwrite = true)
                    syncedFiles.deleteRecursively()
                    if (!result) {
                        val error = RuntimeException("Move failed ($syncedFiles -> ${project.repo})")
                        quickStatusController.error(error)
                        syncStatusMutator.failSync(error)
                    } else {
                        sync.log { "Move completed ($syncedFiles -> ${project.repo})" }
                    }
                } else {
                    if (localRevision == serverRevision) {
                        sync.log { "staging non-synced files: $syncedFiles" }
//                            syncedFiles
//                                .walkTopDown()
//                                .asSequence()
//                                .mapNotNull { resolveDocument(it, syncDir) }
//                                .toList()
//                                .forEach {
//                                    if (isRollback) {
//                                        do sync
//                                    }
//                                    sync.log { "staging: ${it.relativePath}" }
//                                    stage(it)
//                                }
//                            fileStatusProvider?.update()
                    } else {
                        sync.log { "sync to new revision '$localRevision' -> '$serverRevision'" }
                    }

                    val syncRelativePath = File(syncedFiles, REVISION_ZIP_REPOSITORY_DIR)
                    syncRelativePath
                        .walkTopDown()
                        .mapNotNull { syncedFile ->
                            val d = resolveDocument(syncedFile, syncRelativePath) ?: run {
                                if (syncedFile.isFile) {
                                    sync.log { "no document found for $syncedFile" }
                                }
                                return@mapNotNull null
                            }
                            syncedFile to d
                        }
                        .toList()
                        .forEach { (backendRevision: File, localRevision: Document) ->
                            yield()
                            var resolution: String? = null
                            if (true || canUpdateWithBackendRevision(syncContext, localRevision)) {
                                localRevision.file.parentFile.mkdirs()
                                backendRevision.copyTo(localRevision.file, overwrite = true)
                                yield()
                                resolution = "accepted from backend"
                            } else {
                                resolution = "declined from backend, staged"
                                stage(localRevision, sync)
                            }
                            sync.log { "syncing file: ${localRevision.relativePath}: $resolution" }
                        }
                    fileStatusProvider.update()
                }
                currentRevisionInfoController.bumpRevisionTo(serverRevisionInfo)
                fileStatusProvider.assumeCurrentProjectStateSynchronized()
                syncedFiles.deleteRecursively()

                dirRevision = snapshot.zipFile.nameWithoutExtension
                syncStatusMutator.completeSync(serverRevisionInfo.toRevision())
                scope.launch(threading.main) {
                    projectObserver?.invoke(dirRevision, project.repo)
                    quickStatusController.udpate(
                        QuickStatus.SYNCED,
                        currentRevisionInfoController.state.value?.toComment() ?: "null"
                    )
                }
                sync.log { "sending notification on sync completion!" }
                scope.launch {
                    elementHashProvider.notifyProjectFullySynced()
                }
            }
        } catch (e: Exception) {
            sync.log { "ERROR: $e" }
            e.printStackTrace()
            syncStatusMutator.failSync(e)
            scope.launch(threading.main) {
                quickStatusController.error(QuickStatus.SYNC, e)
            }
        }
        reportConflictRaisedDuring(conflictBeforeSync, sync)
        sync.log { "completed!" }
        _refreshFlow.compareAndSet(expect = true, update = false)
        return Result.success(Unit)
    }

    /**
     * Surfaces a conflict that appeared in the backend's status while this
     * operation was in flight.
     */
    private fun reportConflictRaisedDuring(before: Conflicts?, logger: Logger) {
        val current: Conflicts = conflictController.state.value ?: return
        if (current == before || current.projectName != project.name) {
            return
        }
        logger.log { current.describe() }
        quickStatusController.udpate(QuickStatus.CONFLICT, current.comment())
    }

    private suspend fun tryStageChanges(
        localRevision: String,
        files: List<FileHash>,
        logger: Logger): Boolean {

        val localStatus = WikiBackendAPIs.LocalStatus(
            localRevision, files
                .map {
                    WikiBackendAPIs.LocalStatus.FileHash(
                        it.relativePath,
                        it.hash,
                    )
                }
        )
        val response: Response<ResponseBody> = try {
            backendApi.showNotStaged(project.name, localStatus).execute()
        } catch (e: IOException) {
            e.printStackTrace()
            logger.log { "Changes request failed: ${e.message}" }
            quickStatusController.error(QuickStatus.STAGE, e)
            return false
        }

        if (response.code() != 200) {
            logger.log { "Changes request failed with code: ${response.code()}" }
            quickStatusController.error(QuickStatus.STAGE, stagingFailure(response.errorBody()?.string()))
            return false
        }

        val body = response.body()?.string() ?: throw IllegalStateException("Empty body received!")
        logger.log { "Detecting non staged. request: $localStatus" }
        logger.log { "Detecting non staged. response: $body" }
        val notStaged = json.decodeFromString(UnstagedResponse.serializer(), body)

        notStaged.files.forEach {
            val file = File(project.dir, it)
            if (file.isDirectory) {
                return@forEach
            }

            if (!file.exists()) {
                val error = RuntimeException("File for staging did disappeared: $file")
                logger.log { "ERROR: ${error.message}" }
                quickStatusController.error(error)
                return@forEach
            }
            val d = Document(project.dir, origin = file)

            logger.log { "Staging: $it (resolved to: $d)" }
            if (!stage(d, logger)) {
                logger.log { "Staging '$it' failed (see error above)" }
            } else {
                logger.log { "Staged successfully: $it" }
            }
        }

        quickStatusController.udpate(QuickStatus.STAGED)
        return true
    }

    private fun stagingFailure(errorBody: String?): RuntimeException {
        val body = errorBody.orEmpty()
        val shown = if (body.length <= STAGING_ERROR_BODY_LIMIT) {
            body
        } else {
            body.take(STAGING_ERROR_BODY_LIMIT) + "..."
        }
        return RuntimeException("Staging failed with $shown")
    }

    private fun canUpdateWithBackendRevision(
        syncContext: SyncContext,
        localRevision: Document
    ): Boolean {
        //maybe always accept?
        if (!localRevision.file.exists()) {
            return true
        }
        val rollbackRequested = syncContext.rollbackSpecs.files
            .find { it.path == localRevision.relativePath } != null
        return rollbackRequested
    }

    private fun resolveDocument(fileFromSync: File, syncDir: File): Document? {
        if (fileFromSync.isDirectory) {
            return null
        }
        val projectFile = File(project.dir.absolutePath +
                fileFromSync.absolutePath.substring(startIndex = syncDir.absolutePath.length))

        return Document(project.dir, origin = projectFile)
    }

    private class RevisionSnapshot(
        val revision: String,
        val zipFile: File,
    )

    /**
     * Heavy way of sync useful as "first-time-sync".
     */
    @Throws(IOException::class)
    private suspend fun requestLastRevisionSnapshot(files: List<Hashable>): RevisionSnapshot? {
        try {
            val response = if (files.isEmpty()) {
                backendApi.latestRevision(project.name).execute()
            } else {
                backendApi.sync(
                    project.name,
                    RequestBody.create(
                        "application/json; charset=utf-8".toMediaTypeOrNull(),
                        SyncApiPayload.toBody(files)
                    )
                ).execute()
            }
            //Log.that("1. Requesting")

            if (!response.isSuccessful) {
                quickStatusController.error(
                        QuickStatus.SYNC,
                        IOException("error code(${response.code()}) with error: \n" +
                                response.errorBody()?.string()))
                return null
            }
            //Log.that("  response: ${response.code()}")
            val fileName = extractFileName(response.headers().get("Content-Disposition")?:"")
            val input: InputStream = response.body()?.byteStream() ?: return null
            val file = platformDeps.filesDir().absolutePath + "/" + fileName


            FileOutputStream(file, false).use { outputStream ->
                //Log.that("2. Saving to $file")
                var read: Int
                val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
                while (input.read(bytes).also { read = it } != -1) {
                    outputStream.write(bytes, 0, read)
                }
                //Log.that("DONE!")
            }
            val f = File(file)
            return RevisionSnapshot(revision = f.nameWithoutExtension, zipFile = f)
        } catch (e: IOException) {
//            e.printStackTrace()
            throw e
        }
    }

    private fun stage(d: Document, logger: Logger): Boolean {
        val b64 = Base64.getEncoder().encodeToString(d.file.readBytes())
        val relativePath = d.relativePath
        quickStatusController.udpate(QuickStatus.STAGE)

        val response = try {
            backendApi.stage(project.name, WikiBackendAPIs.Staging(
                    listOf(WikiBackendAPIs.FileStaging(relativePath, b64))
            )).execute()
        } catch (e: IOException) {
            e.printStackTrace()
            quickStatusController.error(QuickStatus.STAGE, e)
            return false
        }

        if (response.code() != 200) {
            val errorBody = response.errorBody()?.string() ?: "empty error body"
            logger.log { "Staging '$relativePath' failed (${response.code()}): $errorBody" }
            quickStatusController.error(QuickStatus.STAGE,
                    RuntimeException("Staging failed with $errorBody")
            )
            return false
        } else {
            quickStatusController.udpate(QuickStatus.STAGED)
            return true
        }
    }

    suspend fun commit(message: String): Boolean {
        val commit = defaultLogger.fork("commit")
        commit.log {
            val r: RevisionInfo? = currentRevisionInfoController.state.value
            "message: '$message' current revision: '${r}'"
        }
        quickStatusController.udpate(QuickStatus.COMMIT)
        val conflictBeforeCommit: Conflicts? = conflictController.state.value
        val response: Response<ResponseBody> = try {
            backendApi.commit(
                project.name,
                WikiBackendAPIs.Commitment(message)
            ).execute()
        } catch (e: IOException) {
            commit.log { "Commit failed: ${e.message}" }
            quickStatusController.error(QuickStatus.COMMIT, e)
            return false
        }

        commit.log {
            "response code: ${response.code()}"
        }
        val success = response.code() == 200
        if (success) {
            val body = response.body()?.string()
            if (body != null) {
                try {
                    val commitResponse = json.decodeFromString(CommitResponse.serializer(), body)
                    commit.log { "commit_output: ${commitResponse.commitOutput}" }
                } catch (e: Exception) {
                    commit.log { "Failed to parse commit response: ${e.message}" }
                }
            }
            quickStatusController.udpate(QuickStatus.COMMITED)
            // Refreshes the status, which is what reports a conflict raised by
            // the rebase this commit triggered server-side.
            fileStatusProvider.notifyCommitHappened()
            reportConflictRaisedDuring(conflictBeforeCommit, commit)
        } else {
            val failureMessage = "Commit failed with ${response.errorBody()?.string()}"
            commit.log { failureMessage }
            quickStatusController.error(
                QuickStatus.COMMITED,
                RuntimeException(failureMessage)
            )
        }
        return success
    }

    fun pullOrSync(reason: String, extraLogger: Logger? = null): SyncJob {
        val result: Deferred<Result<Unit>> = scope.async {
            pullOrSyncInternal(reason, if (extraLogger != null) {
                CompositeLogger(defaultLogger, extraLogger)
            } else {
                defaultLogger
            })
        }

        return SyncJob(result)
    }

    private suspend fun pullOrSyncInternal(reason: String, logger: Logger): Result<Unit> {
        logger.log { "Gathering local changes" }
        val stagedChanges = fileStatusProvider.getStagedFiles()
        val haveLocalChanges = stagedChanges.isNotEmpty() || fileStatusProvider.hasChangedFiles()
        logger.log { "initiated! Got local changes: $haveLocalChanges Staged files: ${stagedChanges}" }
        return if (haveLocalChanges) {
            scheduleSync(
                SyncContext(
                    rollbackSpecs = RollbackSpecs(emptyList()),
                    fullSync = needFullSync(),
                    skipStaging = false,
                    reason = reason,
                ),
                logger,
            ).waitResults()
        } else {
            val revision: RevisionInfo = pull(logger)
                .getOrElse { error ->
                    val message = "Pull failure: $error"
                    logger.log { message }
                    return Result.failure(RuntimeException(message))
                }
            logger.log { "Got successful pull to: ${revision}! Ready to sync and throw away local changes!" }
            scheduleSync(
                SyncContext(
                    rollbackSpecs = RollbackSpecs(emptyList()),
                    fullSync = false,
                    skipStaging = true,
                    reason = reason,
                ),
                logger,
            ).waitResults()
        }
    }

    private fun pull(logger: Logger): Result<RevisionInfo> {
        val pulling = loggerForSync(logger).fork("-pull(#${Any().hashCode()}): ")
        pulling.log { "no changes detected. Moving server's HEAD towards." }
        quickStatusController.udpate(QuickStatus.STATUS_UPDATE, "pulling")

        val response = try {
            backendApi.pull(project.name).execute()
        } catch (e: IOException) {
            pulling.log { "Pull failed: ${e.message}" }
            quickStatusController.error(QuickStatus.SYNC, e)
            return Result.failure(e)
        }

        if (!response.isSuccessful) {
            val e = IOException(
                "error code(${response.code()}) with error: \n" +
                        response.errorBody()?.string()
            )
            pulling.log { "Pull failed: ${e.message}" }
            quickStatusController.error(
                QuickStatus.SYNC,
                e
            )
            return Result.failure(e)
        }
        //TODO: maybe use revision from body?
        val body = response.body()?.string() ?: run {
            pulling.log { "Pull failed: Body is empty!" }
            return Result.failure(IllegalStateException("Body is empty"))
        }
        val revision = json.decodeFromString(RevisionInfo.serializer(), body)
        quickStatusController.udpate(QuickStatus.STATUS_UPDATE, "Pulled to: ${revision.revision}")
        pulling.log { "Pull completed: server's head now ${revision}!" }
        return Result.success(revision)
    }

    suspend fun rollback(relativePath: String): Result<Unit> {
        return withContext(scopes.threading.io) {
            val rollbackSpecs = RollbackSpecs(
                files = listOf(
                    FileRollback(
                        path = relativePath
                    )
                )
            )
            val response = try {
                backendApi.rollback(
                    project.name, rollbackSpecs
                ).execute()
            } catch (e: IOException) {
                quickStatusController.error(QuickStatus.STAGE, e)
                return@withContext Result.failure(e)
            }
            if (!response.isSuccessful) {
                val ioException = IOException(
                    "error code(${response.code()}) with error: \n" +
                            response.errorBody()?.string()
                )
                quickStatusController.error(
                    QuickStatus.STAGE,
                    ioException
                )
                return@withContext Result.failure(ioException)
            }

            val syncJob = scheduleSync(
                SyncContext(
                    rollbackSpecs,
                    fullSync = false,
                    skipStaging = false,
                    reason = "rollback of '$relativePath'"
                ),
                defaultLogger,
            )
            val exception = syncJob.waitResults().exceptionOrNull()
            if (exception != null) {
                return@withContext Result.failure(
                    RuntimeException("Sync on rollback failed!", exception))
            }
            return@withContext Result.success(Unit)
        }
    }

    val Hashable.relativePath: String
        get() = this.file.absolutePath.substring(project.repo.absolutePath.length + 1)

}

private const val STAGING_ERROR_BODY_LIMIT = 300

private fun List<Hashable>.flatFilesList(): List<FileHash> {
    return this.flatMap {
        when (it) {
            is DirHash -> it.fileHashes.flatFilesList()
            is FileHash -> listOf(it)
        }
    }
}

private fun extractFileName(contentDisposition: String): String? {
    val filename = contentDisposition.substringAfter("filename=").trim().let {
        URLDecoder.decode(it, "UTF-8")
    }

    return filename
}

private fun RevisionInfo?.toComment(): String {
    if (this == null) {
        return ""
    }

    return " (${this.date.replace("\n", "")})\n${this.revision}\n${this.message.replace("\n","")}"
}

private fun emptyCommit(): Revision = Revision(revision = "", date = "", message = "")

private fun RevisionInfo.toRevision(): Revision = Revision(
    revision = revision,
    date = date,
    message = message,
)