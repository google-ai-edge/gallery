/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.data

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.ai.edge.gallery.common.getModelStorageDir
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "AGModelStorageMigrator"
private const val MIGRATION_TMP_EXT = "migrating"
private const val COPY_BUFFER_SIZE_BYTES = 64 * 1024

/**
 * Migrates cached allowlist and model files from the legacy external files directory to the active
 * [modelsDir] when [getModelStorageDir] switches to internal storage (`context.filesDir`), e.g. on
 * Pixel 10/11 CP4A or Pixel 11 CD1A builds.
 *
 * Only known model files and directories are migrated so unrelated feature directories stored in
 * `getExternalFilesDir(null)` remain untouched. All suspending entry points are main-safe and run
 * disk I/O on the dispatcher supplied by [ioDispatcherProvider].
 */
class ModelStorageMigrator
@VisibleForTesting
internal constructor(
  private val modelsDir: File,
  private val legacyDirProvider: () -> File?,
  private val ioDispatcherProvider: () -> CoroutineDispatcher,
  private val tryRename: (File, File) -> Boolean = { src, dest -> src.renameTo(dest) },
  private val onChunkCopied: suspend () -> Unit = {},
  private val availableBytesProvider: (File) -> Long = { it.usableSpace },
) {
  constructor(
    context: Context,
    ioDispatcherProvider: () -> CoroutineDispatcher,
    modelsDir: File = getModelStorageDir(context),
  ) : this(
    modelsDir = modelsDir,
    legacyDirProvider = { context.getExternalFilesDir(null) },
    ioDispatcherProvider = ioDispatcherProvider,
  )

  private val migrationMutex = Mutex()

  /**
   * Returns whether legacy external storage exists and differs from [modelsDir], so callers can
   * avoid unnecessary pre-migration queries on devices where no migration is needed.
   */
  fun needsMigration(): Boolean {
    val srcRoot = legacyDirProvider() ?: return false
    return needsMigration(srcRoot)
  }

  /**
   * Migrates the cached model allowlist file (e.g. `model_allowlist.json`) from legacy external
   * storage to [modelsDir] if [modelsDir] differs from it.
   */
  suspend fun migrateAllowlistFile(fileName: String) {
    if (!isSafeEntryName(fileName)) return
    withContext(ioDispatcherProvider()) {
      migrationMutex.withLock {
        val srcRoot = legacyDirProvider() ?: return@withLock
        if (!needsMigration(srcRoot)) return@withLock
        val srcFile = File(srcRoot, fileName)
        if (!srcFile.isFile) return@withLock
        val unused = migrateSingleFile(srcFile = srcFile, destFile = File(modelsDir, fileName))
      }
    }
  }

  /**
   * Migrates the given top-level model directories (such as normalized allowlist model directories
   * and [IMPORTS_DIR]) from legacy external storage to [modelsDir] if [modelsDir] differs from it.
   */
  suspend fun migrateModelDirectories(dirNames: Set<String>) {
    if (dirNames.isEmpty()) return
    withContext(ioDispatcherProvider()) {
      migrationMutex.withLock {
        val srcRoot = legacyDirProvider() ?: return@withLock
        if (!needsMigration(srcRoot)) return@withLock
        for (dirName in dirNames) {
          currentCoroutineContext().ensureActive()
          if (!isSafeEntryName(dirName)) continue
          val srcDir = File(srcRoot, dirName)
          if (!srcDir.isDirectory) continue
          val unused =
            migrateDirectoryRecursively(
              srcDir = srcDir,
              destDir = File(modelsDir, dirName),
              continueOnFileFailure = dirName == IMPORTS_DIR,
            )
        }
      }
    }
  }

  private fun needsMigration(srcRoot: File): Boolean =
    srcRoot.exists() && !isSameDirectory(srcRoot, modelsDir)

  private fun isSameDirectory(first: File, second: File): Boolean =
    try {
      first.canonicalFile == second.canonicalFile
    } catch (_: IOException) {
      first.absoluteFile == second.absoluteFile
    }

  private fun isSafeEntryName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name

  private suspend fun migrateDirectoryRecursively(
    srcDir: File,
    destDir: File,
    continueOnFileFailure: Boolean = false,
    sweepStaleTemps: Boolean = true,
  ): Boolean {
    currentCoroutineContext().ensureActive()
    val children = srcDir.listFiles() ?: return !srcDir.exists()
    if (children.isEmpty()) {
      srcDir.delete()
      return true
    }

    if (sweepStaleTemps) {
      val unused = sweepStaleMigrationTempFiles(destDir)
    }

    val destExistedBefore = destDir.exists()
    if (!destExistedBefore) {
      destDir.parentFile?.mkdirs()
      if (tryRename(srcDir, destDir)) {
        Log.d(TAG, "Moved legacy model directory '${srcDir.name}' to internal storage.")
        return true
      }
    }

    val (markerChildren, payloadChildren) =
      children
        .filterNot { it.name.endsWith(".$MIGRATION_TMP_EXT") }
        .partition { it.isFile && it.name.endsWith(".$UNPACKED_FILE_EXT") }
    // Migrate largest payload files first so an ENOSPC failure aborts before tiny siblings or
    // .unpacked readiness markers create a partial destination directory.
    val orderedPayloads = payloadChildren.sortedByDescending { if (it.isFile) it.length() else -1L }

    var allSucceeded = true
    try {
      for (child in orderedPayloads) {
        currentCoroutineContext().ensureActive()
        val destChild = File(destDir, child.name)
        val childSucceeded =
          when {
            child.isDirectory ->
              migrateDirectoryRecursively(
                srcDir = child,
                destDir = destChild,
                sweepStaleTemps = false,
              )
            child.isFile -> migrateSingleFile(srcFile = child, destFile = destChild)
            else -> true
          }
        if (!childSucceeded) {
          allSucceeded = false
          if (child.isFile && !continueOnFileFailure) {
            break
          }
        }
      }

      if (allSucceeded) {
        for (marker in markerChildren) {
          currentCoroutineContext().ensureActive()
          if (!migrateSingleFile(srcFile = marker, destFile = File(destDir, marker.name))) {
            allSucceeded = false
          }
        }
      }
    } finally {
      if (!destExistedBefore && destDir.isDirectory && destDir.listFiles()?.isEmpty() == true) {
        destDir.delete()
      }
      if (srcDir.listFiles()?.isEmpty() == true) {
        srcDir.delete()
      }
    }
    return allSucceeded
  }

  private suspend fun migrateSingleFile(srcFile: File, destFile: File): Boolean {
    currentCoroutineContext().ensureActive()
    val tmpSuffix = ".$TMP_FILE_EXT"
    val isPartialTmpFile = srcFile.name.endsWith(tmpSuffix)

    // Discard a legacy partial .gallerytmp file if the completed file (or its .unpacked zip
    // marker) already exists in modelsDir so the partial file cannot shadow the completed model.
    if (isPartialTmpFile) {
      val baseName = srcFile.name.removeSuffix(tmpSuffix)
      val completedDest = File(destFile.parentFile, baseName)
      val unpackedMarker = File(destFile.parentFile, "$baseName.$UNPACKED_FILE_EXT")
      if (completedDest.isFile || unpackedMarker.isFile) {
        if (!srcFile.delete()) {
          Log.w(
            TAG,
            "Completed file exists, but failed to delete legacy partial '${srcFile.name}'.",
          )
        }
        return true
      }
    }

    deleteStaleMigratingSibling(destFile)

    val migrated =
      when {
        destFile.exists() -> {
          if (destFile.isFile && !srcFile.delete()) {
            Log.w(
              TAG,
              "Destination exists, but failed to delete duplicate legacy file '${srcFile.name}'.",
            )
          }
          destFile.isFile
        }
        !ensureParentDirectory(destFile) -> false
        tryRename(srcFile, destFile) -> {
          Log.d(TAG, "Moved legacy file '${srcFile.name}' to internal storage.")
          true
        }
        else -> copyAndPromoteFile(srcFile = srcFile, destFile = destFile)
      }

    if (migrated && !isPartialTmpFile) {
      deleteStalePartialSibling(destFile)
    }
    return migrated
  }

  private fun ensureParentDirectory(destFile: File): Boolean {
    val parentDir = destFile.parentFile ?: return true
    if (parentDir.exists() || parentDir.mkdirs() || parentDir.isDirectory) {
      return true
    }
    Log.w(TAG, "Failed to create destination parent directory '${parentDir.absolutePath}'.")
    return false
  }

  private suspend fun copyAndPromoteFile(srcFile: File, destFile: File): Boolean {
    val requiredBytes = srcFile.length()
    val targetDir = destFile.parentFile?.takeIf { it.exists() } ?: modelsDir
    val availableBytes = availableBytesProvider(targetDir)
    if (availableBytes < requiredBytes) {
      Log.w(
        TAG,
        "Insufficient storage to migrate '${srcFile.name}': $requiredBytes bytes needed, " +
          "$availableBytes bytes available.",
      )
      return false
    }
    val tmpFile = File(destFile.parentFile, "${destFile.name}.$MIGRATION_TMP_EXT")
    return try {
      copyFileCancellable(srcFile = srcFile, destFile = tmpFile)
      if (!tmpFile.renameTo(destFile)) {
        throw IOException("Failed to rename migrated temp file to '${destFile.absolutePath}'.")
      }
      if (!srcFile.delete()) {
        Log.w(
          TAG,
          "Migrated '${srcFile.name}' to internal storage, but failed to delete legacy copy.",
        )
      } else {
        Log.d(TAG, "Migrated legacy file '${srcFile.name}' to internal storage.")
      }
      true
    } catch (e: CancellationException) {
      tmpFile.delete()
      throw e
    } catch (e: IOException) {
      tmpFile.delete()
      Log.w(TAG, "Failed to migrate legacy file '${srcFile.name}' to internal storage.", e)
      false
    }
  }

  private fun deleteStaleMigratingSibling(destFile: File) {
    val staleMigrating = File(destFile.parentFile, "${destFile.name}.$MIGRATION_TMP_EXT")
    if (staleMigrating.isFile && !staleMigrating.delete()) {
      Log.w(TAG, "Failed to delete orphaned migration temp file '${staleMigrating.name}'.")
    }
  }

  /**
   * Deletes orphaned `*.migrating` temp files left behind by a killed process under [dir] and
   * prunes any directories that become empty as a result of removing them.
   *
   * Returns `true` if at least one `*.migrating` file was removed in [dir]'s subtree.
   */
  private fun sweepStaleMigrationTempFiles(dir: File): Boolean {
    if (!dir.isDirectory) return false
    val entries = dir.listFiles() ?: return false
    var removedAny = false
    for (entry in entries) {
      when {
        entry.isDirectory -> {
          if (sweepStaleMigrationTempFiles(entry)) {
            removedAny = true
          }
        }
        entry.isFile && entry.name.endsWith(".$MIGRATION_TMP_EXT") -> {
          if (entry.delete()) {
            removedAny = true
            Log.d(TAG, "Removed orphaned migration temp file '${entry.name}'.")
          } else {
            Log.w(TAG, "Failed to delete orphaned migration temp file '${entry.name}'.")
          }
        }
      }
    }
    if (removedAny && dir.listFiles()?.isEmpty() == true) {
      dir.delete()
    }
    return removedAny
  }

  private fun deleteStalePartialSibling(completedFile: File) {
    val staleTmpNames = buildList {
      add("${completedFile.name}.$TMP_FILE_EXT")
      val unpackedSuffix = ".$UNPACKED_FILE_EXT"
      if (completedFile.name.endsWith(unpackedSuffix)) {
        add("${completedFile.name.removeSuffix(unpackedSuffix)}.$TMP_FILE_EXT")
      }
    }
    for (staleTmpName in staleTmpNames) {
      val staleTmp = File(completedFile.parentFile, staleTmpName)
      if (staleTmp.isFile && !staleTmp.delete()) {
        Log.w(TAG, "Failed to delete stale partial file '${staleTmp.name}'.")
      }
    }
  }

  private suspend fun copyFileCancellable(srcFile: File, destFile: File) {
    val expectedLength = srcFile.length()
    val buffer = ByteArray(COPY_BUFFER_SIZE_BYTES)
    var totalBytes = 0L
    FileInputStream(srcFile).use { input ->
      FileOutputStream(destFile).use { output ->
        while (true) {
          currentCoroutineContext().ensureActive()
          val bytesRead = input.read(buffer)
          if (bytesRead < 0) break
          output.write(buffer, 0, bytesRead)
          totalBytes += bytesRead
          onChunkCopied()
        }
        output.flush()
      }
    }
    if (totalBytes != expectedLength) {
      throw IOException(
        "Incomplete copy of '${srcFile.name}': expected $expectedLength bytes, copied $totalBytes."
      )
    }
  }

  companion object {
    /**
     * Collects the top-level directory names under [modelsDir] managed for [models] (plus
     * [IMPORTS_DIR] and [SHARED_EXTRA_DATA_DIR]), excluding models whose paths are overridden
     * outside managed model storage or that currently have an active WorkManager download in
     * [activeDownloadModelNames].
     */
    fun collectManagedModelDirNames(
      models: Iterable<Model>,
      activeDownloadModelNames: Set<String> = emptySet(),
    ): Set<String> = buildSet {
      val activeManagedDirNames =
        models
          .filter { it.name in activeDownloadModelNames && isManagedModelDir(it) }
          .map { it.normalizedName }
          .toSet()
      val knownModelNames = models.map { it.name }.toSet()
      val nonImportedModelNames =
        models.filter { !it.downloadInfo.imported }.map { it.name }.toSet()
      val hasActiveImportDownload = activeDownloadModelNames.any { it !in nonImportedModelNames }
      if (!hasActiveImportDownload) {
        add(IMPORTS_DIR)
      }
      val hasActiveSharedExtraDataDownload =
        activeDownloadModelNames.any { it !in knownModelNames } ||
          models.any { model ->
            model.name in activeDownloadModelNames &&
              model.downloadInfo.extraDataFiles.any { it.isSharedAcrossModels }
          }
      if (!hasActiveSharedExtraDataDownload) {
        add(SHARED_EXTRA_DATA_DIR)
      }
      for (model in models) {
        if (isManagedModelDir(model) && model.normalizedName !in activeManagedDirNames) {
          add(model.normalizedName)
        }
      }
    }

    private fun isManagedModelDir(model: Model): Boolean =
      !model.downloadInfo.imported &&
        model.downloadInfo.localModelFilePathOverride.isEmpty() &&
        model.downloadInfo.localRelativeDirPathOverride.isEmpty() &&
        model.normalizedName.isNotEmpty()
  }
}
