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

package com.google.ai.edge.gallery.skills

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.documentfile.provider.DocumentFile
import com.google.ai.edge.gallery.GalleryEvent
import com.google.ai.edge.gallery.common.getJsonResponse
import com.google.ai.edge.gallery.common.openSafeInputStream
import com.google.ai.edge.gallery.data.AllowedSkill
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.SkillAllowlist
import com.google.ai.edge.gallery.firebaseAnalytics
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.proto.copy
import com.google.ai.edge.gallery.proto.skill
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStreamReader
import java.net.URL
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "AGSkillManager"

private const val SKILL_ALLOWLIST_URL = ""

enum class SkillSource(val sourceName: String) {
  BUILTIN("builtin"),
  FEATURED("featured"),
  REMOTE_URL("remote_url"),
  LOCAL_IMPORT("local_import"),
  UNKNOWN("unknown"),
}

enum class SkillAction(val value: String) {
  ADD("add"),
  DELETE("delete"),
  ENABLE("enable"),
  DISABLE("disable"),
  ENABLE_ALL("enable_all"),
  DISABLE_ALL("disable_all"),
}

private data class ReconciledSkillsResult(
  val finalSkills: List<Skill>,
  val droppedSkills: List<Skill>,
  val legacySecretKeysToDelete: List<String>,
)

/**
 * Manages skills backend logic including discovery, loading, DataStore storage, and file
 * operations.
 */
@Singleton
class SkillManager
@VisibleForTesting
internal constructor(
  val dataStoreRepository: DataStoreRepository,
  private val context: Context,
  private val documentTreeResolver: (Uri) -> DocumentFile?,
) : SkillsProvider {
  @Inject
  constructor(
    dataStoreRepository: DataStoreRepository,
    @ApplicationContext context: Context,
  ) : this(
    dataStoreRepository = dataStoreRepository,
    context = context,
    documentTreeResolver = { uri -> DocumentFile.fromTreeUri(context, uri) },
  )

  private val _skills = MutableStateFlow<List<Skill>>(emptyList())
  val skills: StateFlow<List<Skill>> = _skills.asStateFlow()
  var skillLoaded = false
  private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val skillMutationMutex = Mutex()
  private val pendingDeleteJobs = CopyOnWriteArrayList<Job>()

  /**
   * Loads all skills from [DataStoreRepository] and merges them with built-in asset skills.
   * Performs disk reads on [kotlinx.coroutines.Dispatchers.IO] and updates [skills] when finished.
   */
  override suspend fun loadSkills(defaultDisabledSkills: Set<String>) {
    withContext(Dispatchers.IO) {
      skillMutationMutex.withLock {
        // If the skills have not been loaded yet, load them from DataStore and assets and update
        // the state.
        if (!skillLoaded) {
          Log.d(TAG, "Loading skills index...")

          // 1. Load all skills from DataStore.
          val allDataStoreSkills = dataStoreRepository.getAllSkills()
          val dataStoreBuiltInSkills = allDataStoreSkills.filter { it.builtIn }
          val dataStoreCustomSkills = allDataStoreSkills.filter { !it.builtIn }
          Log.d(
            TAG,
            "data store built-in skills:\n${dataStoreBuiltInSkills.joinToString(separator = "\n") { it.name }}",
          )
          Log.d(
            TAG,
            "data store custom skills:\n${dataStoreCustomSkills.joinToString(separator = "\n") { it.name }}",
          )

          // 2. Keep track of the selection state of existing built-in skills.
          val builtInSelectionMap = dataStoreBuiltInSkills.associate {
            it.name to Pair(it.selected, it.userModifiedSelection)
          }
          Log.d(TAG, "data store built-in skills selection map: $builtInSelectionMap")

          // 3. Read and parse SKILL.md files from assets/skills directories.
          val builtInSkills = loadBuiltInSkills(context, builtInSelectionMap, defaultDisabledSkills)
          Log.d(
            TAG,
            "Final built-in skills:\n${builtInSkills.joinToString(separator = "\n") { "${it.name}(${it.selected})" }}",
          )

          // 4. Reconcile persisted skills, copy eligible legacy secrets to per-install keys, then
          // persist the reconciled skills BEFORE deleting old legacy secret keys so a crash between
          // DataStore writes cannot strand a user's saved secret.
          val reconciled = reconcilePersistedSkills(builtInSkills, dataStoreCustomSkills)

          // 5. Update the DataStore with the combined list of skills.
          dataStoreRepository.setSkills(reconciled.finalSkills)

          // 6. Clean up legacy secret keys and orphaned directories after skills are persisted.
          for (legacyKey in reconciled.legacySecretKeysToDelete) {
            dataStoreRepository.deleteSecret(legacyKey)
          }
          val survivingDirs =
            reconciled.finalSkills.mapNotNullTo(mutableSetOf()) {
              it.importDirName.takeIf { d -> d.isNotEmpty() }
            }
          val survivingSecretKeys = reconciled.finalSkills.mapTo(mutableSetOf()) { it.secretKey() }
          for (dropped in reconciled.droppedSkills) {
            if (dropped.secretKey() !in survivingSecretKeys) {
              dataStoreRepository.deleteSecret(dropped.secretKey())
            }
            dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(dropped.name))
            if (dropped.importDirName.isNotEmpty() && dropped.importDirName !in survivingDirs) {
              deleteSkillDirectory(dropped.importDirName)
            }
          }

          // 7. Update state with the final set of skills.
          _skills.value = reconciled.finalSkills

          skillLoaded = true
        } else {
          // If skills were already loaded, re-apply defaultDisabledSkills of the current model to
          // built-in skills that haven't been explicitly modified by the user.
          // This is needed because user may switch to a different model with different
          // defaultDisabledSkills.
          val updatedSkills =
            _skills.value.map { skill ->
              if (skill.builtIn && !skill.userModifiedSelection) {
                val shouldBeSelected = skill.name !in defaultDisabledSkills
                if (skill.selected != shouldBeSelected) {
                  skill.toBuilder().setSelected(shouldBeSelected).build()
                } else {
                  skill
                }
              } else {
                skill
              }
            }
          if (updatedSkills != _skills.value) {
            _skills.value = updatedSkills
            dataStoreRepository.setSkills(updatedSkills)
          }
        }
      }
    }
  }

  /**
   * Fetches the featured skill allowlist from [SKILL_ALLOWLIST_URL].
   *
   * @return A list of [AllowedSkill] entries from the remote allowlist, or an empty list if
   *   unconfigured.
   */
  suspend fun loadSkillAllowlist(): List<AllowedSkill> {
    return withContext(Dispatchers.IO) {
      if (SKILL_ALLOWLIST_URL.isEmpty()) {
        emptyList()
      } else {
        val url = SKILL_ALLOWLIST_URL
        Log.d(TAG, "Fetching skill allowlist from: $url")
        val result =
          getJsonResponse<SkillAllowlist>(url)
            ?: throw IOException("Failed to fetch or parse JSON from $url")

        val allowlist = result.jsonObj
        Log.d(TAG, "Successfully loaded ${allowlist.featuredSkills.size} featured skills.")
        allowlist.featuredSkills
      }
    }
  }

  /**
   * Fetches, parses, and validates a remote skill definition (`SKILL.md`) given its base [url].
   * Automatically adds the parsed skill to DataStore and memory upon validation.
   *
   * @param url The URL pointing to the skill directory or `SKILL.md`.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   * @return The newly added [Skill] proto.
   */
  suspend fun addSkillFromUrl(
    url: String,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ): Skill {
    return withContext(Dispatchers.IO) {
      Log.d(TAG, "Validating skill from URL: $url")

      // 1. Normalize the URL: remove trailing "/SKILL.md" or "/".
      var normalizedUrl = url
      if (normalizedUrl.endsWith("/SKILL.md")) {
        normalizedUrl = normalizedUrl.dropLast("/SKILL.md".length)
      }
      if (normalizedUrl.endsWith("/")) {
        normalizedUrl = normalizedUrl.dropLast(1)
      }
      val skillMdUrl = "$normalizedUrl/SKILL.md"
      Log.d(TAG, "Fetching SKILL.md from: $skillMdUrl")

      // 2. Read url/SKILL.md.
      val mdContent =
        try {
          val connection = URL(skillMdUrl).openConnection()
          InputStreamReader(connection.getInputStream()).use { reader -> reader.readText() }
        } catch (e: Exception) {
          Log.e(TAG, "Error fetching SKILL.md from $skillMdUrl", e)
          throw IOException("Failed to fetch SKILL.md: ${e.message}", e)
        }

      if (mdContent.isEmpty()) {
        throw IllegalArgumentException("SKILL.md is empty at $skillMdUrl")
      }

      // 3. If it exists, read and convert it to proto.
      val (skillProto, errors) =
        convertSkillMdToProto(mdContent, builtIn = false, selected = true, skillUrl = normalizedUrl)

      // 4. If conversion failed, report error.
      if (errors.isNotEmpty()) {
        throw IllegalArgumentException(
          "Error parsing SKILL.md from $skillMdUrl: ${errors.joinToString(", ")}"
        )
      }

      val skill =
        skillProto ?: throw IllegalArgumentException("Error converting SKILL.md to proto.")

      // 5. Wait for any in-flight deletions, validate normalized-name uniqueness, clear any stale
      // legacy secret, and persist with a fresh per-install ID.
      awaitPendingDeletes()
      skillMutationMutex.withLock {
        require(skill.canonicalId().isNotEmpty()) { "Invalid skill name '${skill.name}'." }
        findConflictingSkill(skill.name)?.let { conflictingSkill ->
          throw IllegalArgumentException(
            "A skill with a conflicting name ('${conflictingSkill.name}') already exists."
          )
        }

        // 6. Assign a fresh per-install ID, clear any orphaned legacy secret, and persist.
        val skillWithId = skill.copy { installId = UUID.randomUUID().toString() }
        dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(skillWithId.name))
        addSkillInternal(
          skill = skillWithId,
          addToDataStore = true,
          persistImmediately = true,
          featuredSkills = featuredSkills,
        )
        Log.d(TAG, "Successfully added skill from URL: ${skillWithId.name}")
        skillWithId
      }
    }
  }

  /**
   * Checks if a replaceable non-built-in skill with the exact same name as the skill defined in
   * [directoryUri]'s `SKILL.md` file already exists (returns `false` for built-in skills or
   * look-alike normalized-name collisions, which are rejected rather than replaced).
   */
  suspend fun checkLocalSkillExisted(directoryUri: Uri): Boolean =
    withContext(Dispatchers.IO) {
      val parsedSkill = parseSkillFromDirectory(directoryUri) ?: return@withContext false
      val matchingSkills = _skills.value.filter { matchesSkillName(it.name, parsedSkill.name) }
      matchingSkills.isNotEmpty() &&
        matchingSkills.all { !it.builtIn && it.name == parsedSkill.name }
    }

  /**
   * Checks if a built-in skill with the same name as the skill defined in the provided
   * [directoryUri]'s SKILL.md file already exists.
   */
  suspend fun checkBuiltInSkillExistedForImportedSkill(directoryUri: Uri): Boolean =
    withContext(Dispatchers.IO) {
      Log.d(TAG, "Checking whether a built-in skill exists for the selected directory.")
      val parsedSkill = parseSkillFromDirectory(directoryUri) ?: return@withContext false
      _skills.value.any { it.builtIn && matchesSkillName(it.name, parsedSkill.name) }
    }

  private fun parseSkillFromDirectory(directoryUri: Uri): Skill? {
    val skillMdFile =
      try {
        val rootFile = documentTreeResolver(directoryUri)
        rootFile?.findFile("SKILL.md")
      } catch (e: Exception) {
        Log.w(TAG, "Failed to access selected skill directory.", e)
        return null
      }

    if (skillMdFile == null || !skillMdFile.exists()) {
      Log.w(TAG, "SKILL.md not found in the selected directory.")
      return null
    }

    val mdContent =
      try {
        openSafeInputStream(context, skillMdFile.uri)?.use { inputStream ->
          inputStream.bufferedReader().use { it.readText() }
        }
      } catch (e: Exception) {
        Log.e(TAG, "Error reading SKILL.md", e)
        return null
      } ?: ""

    if (mdContent.isEmpty()) {
      Log.w(TAG, "SKILL.md is empty.")
      return null
    }

    val (skillProto, errors) = convertSkillMdToProto(mdContent, builtIn = false, selected = false)

    if (errors.isNotEmpty() || skillProto == null) {
      Log.w(TAG, "Error parsing SKILL.md: ${errors.joinToString(", ")}")
      return null
    }

    return skillProto
  }

  /**
   * Imports, parses, and copies a local skill directory from [directoryUri] into an isolated
   * internal storage directory.
   *
   * @param directoryUri The tree URI of the selected skill directory.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   * @return The imported [Skill] proto containing its local internal import path.
   */
  suspend fun addSkillFromLocalImport(
    directoryUri: Uri,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ): Skill {
    return withContext(Dispatchers.IO) {
      Log.d(TAG, "Validating skill from selected local directory.")

      // Get the DocumentFile representing the selected directory
      val rootFile =
        try {
          documentTreeResolver(directoryUri)
        } catch (e: IllegalArgumentException) {
          throw FileNotFoundException("Failed to access the selected directory.").initCause(e)
        } ?: throw FileNotFoundException("Failed to access the selected directory.")

      // Find the SKILL.md file within that directory
      val skillMdFile = rootFile.findFile("SKILL.md")

      if (skillMdFile == null || !skillMdFile.exists()) {
        throw FileNotFoundException("SKILL.md not found in the selected directory.")
      }

      // Read the content using the correctly resolved URI
      val mdContent =
        try {
          openSafeInputStream(context, skillMdFile.uri)?.use { inputStream ->
            inputStream.bufferedReader().use { it.readText() }
          }
        } catch (e: Exception) {
          Log.e(TAG, "Error reading SKILL.md", e)
          throw IOException("Failed to read SKILL.md: ${e.message}", e)
        } ?: ""

      val (skillProto, errors) = convertSkillMdToProto(mdContent, builtIn = false, selected = true)

      if (errors.isNotEmpty()) {
        throw IllegalArgumentException("Error parsing SKILL.md: ${errors.joinToString(", ")}")
      }

      val parsedSkill =
        skillProto ?: throw IllegalArgumentException("Unknown error during SKILL.md conversion.")

      require(parsedSkill.canonicalId().isNotEmpty()) {
        "Invalid skill name '${parsedSkill.name}'."
      }
      val initialMatches = _skills.value.filter { matchesSkillName(it.name, parsedSkill.name) }
      if (initialMatches.any { it.builtIn }) {
        throw IllegalArgumentException(
          "A built-in skill with the name '${parsedSkill.name}' already exists."
        )
      }
      initialMatches
        .firstOrNull { it.name != parsedSkill.name }
        ?.let { lookAlike ->
          throw IllegalArgumentException(
            "A skill with a conflicting name ('${lookAlike.name}') already exists."
          )
        }

      val destDir = allocateSkillDestinationDir()
      val newImportDirName = destDir.relativeTo(context.filesDir).path
      if (!destDir.mkdirs() && !destDir.isDirectory) {
        throw IOException("Failed to create skill destination directory.")
      }
      val destRootCanonical = destDir.canonicalFile

      // Recursive function to copy a DocumentFile into an isolated destination directory.
      fun copyDocumentFile(source: DocumentFile, dest: File) {
        ensureActive()
        if (source.isDirectory) {
          dest.mkdirs()
          for (child in source.listFiles()) {
            ensureActive()
            val childName = child.name
            if (childName == null || !isValidImportEntryName(childName)) {
              throw IOException("Invalid entry name in imported skill: '$childName'")
            }
            val childDest = File(dest, childName)
            val childCanonical = childDest.canonicalFile
            if (!childCanonical.toPath().startsWith(destRootCanonical.toPath())) {
              throw IOException("Imported skill entry escapes destination directory: '$childName'")
            }
            copyDocumentFile(child, childDest)
          }
        } else if (source.isFile) {
          Log.d(TAG, "Copying file ${source.name} to ${dest.path}")
          val inputStream =
            openSafeInputStream(context, source.uri)
              ?: throw IOException("Failed to open imported file '${source.name}'.")
          inputStream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        }
      }

      val skillWithDir = parsedSkill.copy {
        importDirName = newImportDirName
        installId = UUID.randomUUID().toString()
      }
      var persisted = false
      try {
        copyDocumentFile(rootFile, destDir)
        ensureActive()

        // Wait for any pending background deletions, then atomically persist the new/replacement
        // skill in DataStore, update in-memory state, and clean up replaced directories/secrets
        // under a single mutex acquisition so no concurrent writer or cancellation can split them.
        awaitPendingDeletes()
        skillMutationMutex.withLock {
          val currentMatches = _skills.value.filter { matchesSkillName(it.name, parsedSkill.name) }
          if (currentMatches.any { it.builtIn }) {
            throw IllegalArgumentException(
              "A built-in skill with the name '${parsedSkill.name}' already exists."
            )
          }
          currentMatches
            .firstOrNull { it.name != parsedSkill.name }
            ?.let { lookAlike ->
              throw IllegalArgumentException(
                "A skill with a conflicting name ('${lookAlike.name}') already exists."
              )
            }
          if (currentMatches.isEmpty()) {
            dataStoreRepository.addSkill(skillWithDir)
          } else {
            val removedNames = currentMatches.mapTo(mutableSetOf()) { it.name }
            val updatedPersistedSkills =
              dataStoreRepository.getAllSkills().filter { it.name !in removedNames } + skillWithDir
            dataStoreRepository.setSkills(updatedPersistedSkills)
          }
          persisted = true

          if (currentMatches.isNotEmpty()) {
            val removedNames = currentMatches.mapTo(mutableSetOf()) { it.name }
            for (replaced in currentMatches) {
              logSkillDeleted(skill = replaced, featuredSkills = featuredSkills)
            }
            _skills.update { currentSkills -> currentSkills.filter { it.name !in removedNames } }
            for (replaced in currentMatches) {
              deleteSkillDirectoryIfUnused(replaced.importDirName)
              deleteSkillSecrets(replaced)
            }
          }
          dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(skillWithDir.name))
          addSkillInternal(
            skill = skillWithDir,
            addToDataStore = false,
            persistImmediately = false,
            featuredSkills = featuredSkills,
          )
        }
      } catch (e: Exception) {
        if (!persisted) {
          destDir.deleteRecursively()
        }
        throw e
      }
      Log.d(TAG, "Successfully added skill from local import: ${skillWithDir.name}")
      skillWithDir
    }
  }

  /**
   * Adds [skill] to the in-memory state flow and optionally persists it to [DataStoreRepository].
   *
   * @param skill The skill to add.
   * @param addToDataStore Whether to save the skill to DataStore asynchronously.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   */
  fun addSkill(
    skill: Skill,
    addToDataStore: Boolean,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ) {
    addSkillInternal(
      skill = skill,
      addToDataStore = addToDataStore,
      persistImmediately = false,
      featuredSkills = featuredSkills,
    )
  }

  private fun addSkillInternal(
    skill: Skill,
    addToDataStore: Boolean,
    persistImmediately: Boolean,
    featuredSkills: List<AllowedSkill>,
  ) {
    Log.d(TAG, "Adding skill: $skill")

    val canonicalName = skill.canonicalId()
    require(canonicalName.isNotEmpty()) { "Invalid skill name '${skill.name}'." }
    val skillToAdd = ensureInstallId(skill)

    // Atomically reject normalized-name collisions before updating state.
    var conflictingSkill: Skill? = null
    _skills.update { currentSkills ->
      conflictingSkill = null
      val existingConflict = currentSkills.firstOrNull { it.canonicalId() == canonicalName }
      if (existingConflict != null) {
        conflictingSkill = existingConflict
        currentSkills
      } else if (skillToAdd.builtIn) {
        currentSkills + skillToAdd
      } else {
        val firstCustomIndex = currentSkills.indexOfFirst { !it.builtIn }
        if (firstCustomIndex == -1) {
          currentSkills + skillToAdd
        } else {
          currentSkills.toMutableList().apply { add(firstCustomIndex, skillToAdd) }
        }
      }
    }
    conflictingSkill?.let { conflict ->
      throw IllegalArgumentException(
        "A skill with a conflicting name ('${conflict.name}') already exists."
      )
    }

    firebaseAnalytics?.logEvent(
      GalleryEvent.SKILL_MANAGEMENT.id,
      getSkillLoggingParams(skillToAdd, featuredSkills).apply {
        putString("action", SkillAction.ADD.value)
      },
    )

    if (addToDataStore) {
      if (persistImmediately) {
        dataStoreRepository.addSkill(skillToAdd)
      } else {
        coroutineScope.launch {
          skillMutationMutex.withLock {
            val liveSkill =
              _skills.value.firstOrNull { isSameSkill(it, skillToAdd) } ?: return@withLock
            dataStoreRepository.addSkill(liveSkill)
          }
        }
      }
    }
  }

  /**
   * Removes a single skill by [name] from in-memory state, disk storage, and DataStore.
   *
   * @param name The unique name of the skill to delete.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   */
  fun deleteSkill(name: String, featuredSkills: List<AllowedSkill> = emptyList()) {
    // Locate the skill to be deleted.
    val skill = _skills.value.firstOrNull { it.name == name } ?: return

    logSkillDeleted(skill, featuredSkills)

    // Update state.
    _skills.update { currentSkills -> currentSkills.filter { it.name != name } }

    val deleteJob =
      coroutineScope.launch(start = CoroutineStart.LAZY) {
        skillMutationMutex.withLock {
          val liveSkills = _skills.value
          deleteSkillDirectoryIfUnused(skill.importDirName, liveSkills)

          val nameReinstalled = liveSkills.any { it.name == name }

          // Delete the per-install secret; only clear the legacy raw-name secret if no replacement
          // with the same name is currently installed.
          dataStoreRepository.deleteSecret(skill.secretKey())
          if (!nameReinstalled) {
            dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(skill.name))
          }

          // Remove the deleted record from DataStore. If a replacement with the same name was
          // installed before this lock was acquired, strip only the deleted installId so the stale
          // record cannot resurrect and displace the replacement on next restart.
          if (!nameReinstalled) {
            dataStoreRepository.deleteSkill(name)
          } else if (skill.installId.isNotEmpty()) {
            val allPersisted = dataStoreRepository.getAllSkills()
            val remaining = allPersisted.filterNot { it.installId == skill.installId }
            if (remaining.size != allPersisted.size) {
              dataStoreRepository.setSkills(remaining)
            }
          }
        }
      }
    pendingDeleteJobs.add(deleteJob)
    deleteJob.invokeOnCompletion { pendingDeleteJobs.remove(deleteJob) }
    deleteJob.start()
  }

  private suspend fun awaitPendingDeletes() {
    for (job in pendingDeleteJobs.toList()) {
      job.join()
    }
  }

  private fun deleteSkillDirectoryIfUnused(
    importDirName: String,
    liveSkills: List<Skill> = _skills.value,
  ) {
    if (importDirName.isNotEmpty() && liveSkills.none { it.importDirName == importDirName }) {
      deleteSkillDirectory(importDirName)
    }
  }

  /**
   * Removes multiple skills specified by [names] from in-memory state, disk storage, and DataStore.
   *
   * @param names A set of skill names to delete.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   */
  suspend fun deleteSkills(names: Set<String>, featuredSkills: List<AllowedSkill> = emptyList()) {
    withContext(Dispatchers.IO) {
      awaitPendingDeletes()
      skillMutationMutex.withLock {
        val skillsToDelete = _skills.value.filter { names.contains(it.name) }
        if (skillsToDelete.isEmpty()) {
          return@withLock
        }

        for (skill in skillsToDelete) {
          logSkillDeleted(skill, featuredSkills)
        }

        // Update state.
        _skills.update { currentSkills -> currentSkills.filter { !names.contains(it.name) } }

        // Delete all unshared imported files and saved secrets for the deleted skills.
        val liveSkills = _skills.value
        for (skill in skillsToDelete) {
          deleteSkillDirectoryIfUnused(skill.importDirName, liveSkills)
          deleteSkillSecrets(skill)
        }

        // Delete skills from data store.
        dataStoreRepository.deleteSkills(names)
      }
    }
  }

  /**
   * Updates the selection (enabled/disabled) state of [skill] in memory and DataStore.
   *
   * @param skill The skill to modify.
   * @param selected True if the skill should be enabled, false otherwise.
   * @param featuredSkills Optional list of featured skills for analytics tagging.
   */
  fun setSkillSelected(
    skill: Skill,
    selected: Boolean,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ) {
    firebaseAnalytics?.logEvent(
      GalleryEvent.SKILL_MANAGEMENT.id,
      getSkillLoggingParams(skill, featuredSkills).apply {
        putString("action", if (selected) SkillAction.ENABLE.value else SkillAction.DISABLE.value)
      },
    )

    // Mutate the live stored entry by skill identity so fields assigned on install (such as
    // installId) are preserved and a stale call cannot toggle a same-name replacement.
    _skills.update { currentSkills ->
      currentSkills.map { curSkill ->
        if (isSameSkill(curSkill, skill)) {
          curSkill.copy {
            this.selected = selected
            userModifiedSelection = true
          }
        } else {
          curSkill
        }
      }
    }

    // Update data store under skillMutationMutex using the live skill entry so concurrent renames
    // persist under the current name and read-modify-write updates cannot race.
    coroutineScope.launch {
      skillMutationMutex.withLock {
        val liveSkill = _skills.value.firstOrNull { isSameSkill(it, skill) } ?: return@withLock
        dataStoreRepository.setSkillSelected(liveSkill, liveSkill.selected)
      }
    }
  }

  /**
   * Updates the selection (enabled/disabled) state of all skills in memory and DataStore.
   *
   * @param selected True to enable all skills, false to disable all skills.
   */
  fun setAllSkillsSelected(selected: Boolean) {
    // Update state.
    _skills.update { currentSkills ->
      currentSkills.map { skill ->
        skill.toBuilder().setSelected(selected).setUserModifiedSelection(true).build()
      }
    }

    Log.d(
      TAG,
      "Analytics: skill_management, action=${if (selected) SkillAction.ENABLE_ALL.value else SkillAction.DISABLE_ALL.value}",
    )
    firebaseAnalytics?.logEvent(
      GalleryEvent.SKILL_MANAGEMENT.id,
      Bundle().apply {
        putString(
          "action",
          if (selected) SkillAction.ENABLE_ALL.value else SkillAction.DISABLE_ALL.value,
        )
      },
    )

    // Update data store under skillMutationMutex to serialize against read-modify-write updates.
    coroutineScope.launch {
      skillMutationMutex.withLock { dataStoreRepository.setAllSkillsSelected(selected) }
    }
  }

  /** Returns all skills currently marked as selected (enabled). */
  fun getSelectedSkills(): List<Skill> {
    return _skills.value.filter { it.selected }
  }

  private fun matchesSkillName(actualName: String, targetName: String): Boolean {
    val canonicalActual = SkillIdentity.canonicalName(actualName)
    val canonicalTarget = SkillIdentity.canonicalName(targetName)
    return canonicalActual.isNotEmpty() && canonicalActual == canonicalTarget
  }

  private fun findConflictingSkill(
    name: String,
    skills: List<Skill> = _skills.value,
    excludeSkill: Skill? = null,
  ): Skill? {
    val canonicalTarget = SkillIdentity.canonicalName(name)
    if (canonicalTarget.isEmpty()) return null
    return skills.firstOrNull { curSkill ->
      !isSameSkill(curSkill, excludeSkill) && curSkill.canonicalId() == canonicalTarget
    }
  }

  private fun isSameSkill(candidate: Skill, target: Skill?): Boolean {
    if (target == null) return false
    return if (target.installId.isNotEmpty() && candidate.installId.isNotEmpty()) {
      candidate.installId == target.installId
    } else {
      candidate.name == target.name
    }
  }

  private fun ensureInstallId(skill: Skill): Skill {
    if (skill.installId.isNotEmpty()) return skill
    val assignedId =
      if (skill.builtIn) {
        skill.effectiveInstallId()
      } else {
        UUID.randomUUID().toString()
      }
    return skill.copy { installId = assignedId }
  }

  private fun logSkillDeleted(skill: Skill, featuredSkills: List<AllowedSkill>) {
    val loggingParams = getSkillLoggingParams(skill, featuredSkills)
    Log.d(
      TAG,
      "Analytics: skill_management, action=${SkillAction.DELETE.value}, params=$loggingParams",
    )
    firebaseAnalytics?.logEvent(
      GalleryEvent.SKILL_MANAGEMENT.id,
      loggingParams.apply { putString("action", SkillAction.DELETE.value) },
    )
  }

  /**
   * Resolves [importDirName] to a directory strictly inside `filesDir/skills/`, or returns `null`
   * if [importDirName] is empty, resolves to `filesDir/skills` itself, or escapes
   * `filesDir/skills/`.
   */
  private fun resolveBoundedSkillDir(importDirName: String): File? {
    if (importDirName.isEmpty()) return null
    return try {
      val skillsRootCanonical = File(context.filesDir, "skills").canonicalFile.toPath()
      val skillDir = context.filesDir.resolve(importDirName)
      val skillDirCanonical = skillDir.canonicalFile.toPath()
      if (
        skillDirCanonical == skillsRootCanonical ||
          !skillDirCanonical.startsWith(skillsRootCanonical)
      ) {
        null
      } else {
        skillDir
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to resolve skill directory: $importDirName", e)
      null
    }
  }

  /**
   * Deletes [importDirName] under `filesDir/skills/` when non-empty and canonically contained
   * inside the skills root. Note: Performs blocking disk I/O; must be called within a
   * [kotlinx.coroutines.Dispatchers.IO] context.
   */
  private fun deleteSkillDirectory(importDirName: String) {
    if (importDirName.isEmpty()) return
    val targetDir = resolveBoundedSkillDir(importDirName)
    if (targetDir == null) {
      Log.w(TAG, "Skipping deletion of out-of-bounds skill directory: $importDirName")
      return
    }
    try {
      targetDir.deleteRecursively()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to delete skill directory: $importDirName", e)
    }
  }

  private fun deleteSkillSecrets(skill: Skill) {
    dataStoreRepository.deleteSecret(skill.secretKey())
    dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(skill.name))
  }

  private fun reconcilePersistedSkills(
    builtInSkills: List<Skill>,
    dataStoreCustomSkills: List<Skill>,
  ): ReconciledSkillsResult {
    val builtInCanonicalIds = builtInSkills.mapTo(mutableSetOf()) { it.canonicalId() }
    val collidedBuiltInCanonicalIds = mutableSetOf<String>()
    val droppedSkills = mutableListOf<Skill>()
    val legacySecretKeysToDelete = mutableListOf<String>()
    val customGroups = mutableMapOf<String, MutableList<Skill>>()

    for (customSkill in dataStoreCustomSkills) {
      val canonicalId = customSkill.canonicalId()
      if (canonicalId.isEmpty() || canonicalId in builtInCanonicalIds) {
        Log.w(
          TAG,
          "Dropping persisted custom skill '${customSkill.name}' due to built-in or invalid name conflict",
        )
        if (canonicalId in builtInCanonicalIds) {
          collidedBuiltInCanonicalIds.add(canonicalId)
        }
        droppedSkills.add(customSkill)
        continue
      }
      customGroups.getOrPut(canonicalId) { mutableListOf() }.add(customSkill)
    }

    for (builtInSkill in builtInSkills) {
      val legacyKey = SkillIdentity.legacySecretKey(builtInSkill.name)
      if (builtInSkill.canonicalId() in collidedBuiltInCanonicalIds) {
        legacySecretKeysToDelete.add(legacyKey)
      } else if (copyLegacySecretToInstallKey(builtInSkill)) {
        legacySecretKeysToDelete.add(legacyKey)
      }
    }

    val survivingCustomByOriginal = IdentityHashMap<Skill, Skill>()
    for ((_, group) in customGroups) {
      val hadCollision = group.size > 1
      // DataStore prepends newly added custom skills, so the last entry is the earliest installed
      // skill and wins over a later look-alike.
      val keptOriginal = group.last()
      for (dropped in group) {
        if (dropped !== keptOriginal) {
          Log.w(
            TAG,
            "Dropping colliding custom skill '${dropped.name}' in favor of '${keptOriginal.name}'",
          )
          droppedSkills.add(dropped)
        }
      }
      val migrated = ensureInstallId(keptOriginal)
      val legacyKey = SkillIdentity.legacySecretKey(keptOriginal.name)
      if (hadCollision) {
        // Do not auto-migrate ambiguous legacy secrets across colliding look-alike skills.
        legacySecretKeysToDelete.add(legacyKey)
      } else if (keptOriginal.installId.isEmpty() && copyLegacySecretToInstallKey(migrated)) {
        legacySecretKeysToDelete.add(legacyKey)
      }
      survivingCustomByOriginal[keptOriginal] = migrated
    }

    val finalSkills = builtInSkills.toMutableList()
    for (customSkill in dataStoreCustomSkills) {
      survivingCustomByOriginal[customSkill]?.let { finalSkills.add(it) }
    }
    return ReconciledSkillsResult(
      finalSkills = finalSkills,
      droppedSkills = droppedSkills,
      legacySecretKeysToDelete = legacySecretKeysToDelete,
    )
  }

  private fun copyLegacySecretToInstallKey(skill: Skill): Boolean {
    val legacyKey = SkillIdentity.legacySecretKey(skill.name)
    val legacySecret = dataStoreRepository.readSecret(legacyKey)
    if (legacySecret.isNullOrEmpty()) return false
    val newKey = skill.secretKey()
    if (dataStoreRepository.readSecret(newKey).isNullOrEmpty()) {
      dataStoreRepository.saveSecret(key = newKey, value = legacySecret)
    }
    return true
  }

  @VisibleForTesting
  internal fun resolveSkill(skills: List<Skill>, query: String): Skill? {
    val sanitizedQuery = SlashSkillMatcher.sanitizeLookupName(query)
    val canonicalQuery = SkillIdentity.canonicalName(sanitizedQuery)
    if (canonicalQuery.isEmpty()) return null

    val candidates = skills.filter { it.canonicalId() == canonicalQuery }
    if (candidates.isEmpty()) return null
    return candidates.firstOrNull { it.builtIn && it.name == sanitizedQuery }
      ?: candidates.firstOrNull { it.builtIn }
      ?: candidates.firstOrNull { it.name == sanitizedQuery }
      ?: candidates.firstOrNull { it.name.equals(sanitizedQuery, ignoreCase = true) }
      ?: candidates.first()
  }

  /**
   * Looks up a skill by canonical ID, matching across leading slashes, case, and separators
   * deterministically.
   */
  fun getSkill(name: String): Skill? {
    return resolveSkill(_skills.value, name)
  }

  override suspend fun getAvailableSkills(): List<Skill> {
    return getSelectedSkills()
  }

  override suspend fun getAllSkills(): List<Skill> {
    return _skills.value
  }

  override suspend fun loadSkill(skillName: String): Skill? {
    return resolveSkill(getSelectedSkills(), skillName)
  }

  override suspend fun loadSkillIncludingDisabled(skillName: String): Skill? {
    return resolveSkill(_skills.value, skillName)
  }

  /**
   * Returns a formatted multi-line summary of all currently selected skill names and descriptions.
   */
  fun getSelectedSkillsNamesAndDescriptions(): String {
    return this.getSelectedSkills().joinToString("\n") { skill ->
      "- ${skill.name}: ${skill.description}"
    }
  }

  /** Saves or updates a custom skill. */
  suspend fun saveSkillEdit(
    index: Int,
    name: String,
    description: String,
    instructions: String,
    scriptsContent: Map<String, String>,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ): Skill {
    return withContext(Dispatchers.IO) {
      awaitPendingDeletes()
      skillMutationMutex.withLock {
        Log.d(TAG, "saveSkillEdit: $name")

        val currentSkills = _skills.value
        val isNewSkill = index < 0 || index >= currentSkills.size

        if (isNewSkill) {
          Log.d(TAG, "Saving new skill: $name")

          val normalizedName = name.replace("\\s+".toRegex(), "-")
          require(
            SkillIdentity.canonicalName(normalizedName).isNotEmpty() &&
              isValidImportEntryName(normalizedName)
          ) {
            "Invalid skill name '$name'."
          }

          // Check for normalized-name conflict.
          findConflictingSkill(normalizedName, currentSkills)?.let { conflictingSkill ->
            throw IllegalArgumentException(
              "A skill with a conflicting name ('${conflictingSkill.name}') already exists."
            )
          }

          val skillDestDir = allocateSkillDestinationDir()
          val targetImportDirName = skillDestDir.relativeTo(context.filesDir).path
          val scriptDestDir = File(skillDestDir, "scripts")
          var persisted = false
          try {
            // Create directories
            skillDestDir.mkdirs()
            scriptDestDir.mkdirs()
            val skillMdFile = File(skillDestDir, "SKILL.md")

            // Write SKILL.md
            writeSkillMd(skillMdFile, normalizedName, description, instructions)

            // Save scripts
            saveScripts(scriptDestDir, scriptsContent)

            // Create and add new skill proto with a fresh per-install ID.
            val newSkill = skill {
              this.name = normalizedName
              this.description = description
              this.instructions = instructions
              builtIn = false
              selected = true
              skillUrl = ""
              importDirName = targetImportDirName
              installId = UUID.randomUUID().toString()
            }
            dataStoreRepository.deleteSecret(SkillIdentity.legacySecretKey(normalizedName))
            addSkillInternal(
              skill = newSkill,
              addToDataStore = true,
              persistImmediately = true,
              featuredSkills = featuredSkills,
            )
            persisted = true
            newSkill
          } catch (t: Throwable) {
            if (!persisted) {
              runCatching { skillDestDir.deleteRecursively() }
            }
            throw t
          }
        } else {
          Log.d(TAG, "Saving skill edit: $name")

          // Editing existing skill
          val existingSkill = currentSkills[index]
          val oldName = existingSkill.name
          val normalizedNewName = name.replace("\\s+".toRegex(), "-")
          require(
            SkillIdentity.canonicalName(normalizedNewName).isNotEmpty() &&
              isValidImportEntryName(normalizedNewName)
          ) {
            "Invalid skill name '$name'."
          }
          require(!existingSkill.builtIn) { "Cannot edit built-in skills." }

          if (oldName != normalizedNewName) {
            Log.d(TAG, "Renaming skill from $oldName to $normalizedNewName")

            // Check for normalized-name conflict against all other installed skills.
            findConflictingSkill(normalizedNewName, currentSkills, excludeSkill = existingSkill)
              ?.let { conflictingSkill ->
                throw IllegalArgumentException(
                  "A skill with a conflicting name ('${conflictingSkill.name}') already exists."
                )
              }
          }

          var allocatedDir: File? = null
          var copiedSecretKey: String? = null
          var previousPersistedSkills: List<Skill>? = null
          var committedToSkills = false
          try {
            // Verify target existence and conflicts before writing files, secrets, or DataStore,
            // reading live selection flags from `_skills`.
            val preCommitSkills = _skills.value
            val liveExistingSkill =
              preCommitSkills.firstOrNull { isSameSkill(it, existingSkill) }
                ?: error("Skill '$oldName' no longer exists.")
            findConflictingSkill(normalizedNewName, preCommitSkills, excludeSkill = existingSkill)
              ?.let { conflict ->
                throw IllegalArgumentException(
                  "A skill with a conflicting name ('${conflict.name}') already exists."
                )
              }

            val updatedImportDirName: String
            if (
              liveExistingSkill.importDirName.isNotEmpty() || liveExistingSkill.skillUrl.isEmpty()
            ) {
              val boundedExistingDir = resolveBoundedSkillDir(liveExistingSkill.importDirName)
              val sharesLegacyDir =
                liveExistingSkill.importDirName.isNotEmpty() &&
                  preCommitSkills.any {
                    !isSameSkill(it, liveExistingSkill) &&
                      it.importDirName == liveExistingSkill.importDirName
                  }
              // Allocate a fresh UUID directory whenever the skill has no bounded directory under
              // filesDir/skills/ or shares a legacy directory with another skill.
              val skillDestDir =
                if (boundedExistingDir != null && !sharesLegacyDir) {
                  boundedExistingDir
                } else {
                  allocateSkillDestinationDir().also { allocatedDir = it }
                }
              skillDestDir.mkdirs()
              updatedImportDirName = skillDestDir.relativeTo(context.filesDir).path
              val newScriptDestDir = File(skillDestDir, "scripts")
              val newSkillMdFile = File(skillDestDir, "SKILL.md")

              // Update SKILL.md
              writeSkillMd(newSkillMdFile, normalizedNewName, description, instructions)

              // Update scripts: Clear existing scripts and save new ones.
              newScriptDestDir.deleteRecursively()
              newScriptDestDir.mkdirs()
              saveScripts(newScriptDestDir, scriptsContent)
            } else {
              // Preserve empty importDirName for remote URL skills so resolveBaseUrl keeps using
              // skillUrl.
              updatedImportDirName = ""
            }

            // Update skill proto preserving the per-install ID and live selection flags.
            val resolvedInstallId =
              liveExistingSkill.installId.ifEmpty { UUID.randomUUID().toString() }
            val updatedSkill = liveExistingSkill.copy {
              this.name = normalizedNewName
              this.description = description
              this.instructions = instructions
              this.importDirName = updatedImportDirName
              this.installId = resolvedInstallId
            }

            // Copy secret to the new key and persist the updated skill before publishing to
            // `_skills`, so concurrent readers always observe a readable secret key and DataStore
            // failures never leave `_skills` ahead of persistence.
            val oldSecretKey = existingSkill.secretKey()
            val newSecretKey = updatedSkill.secretKey()
            if (oldSecretKey != newSecretKey) {
              val existingSecret = dataStoreRepository.readSecret(oldSecretKey)
              if (!existingSecret.isNullOrEmpty()) {
                dataStoreRepository.saveSecret(key = newSecretKey, value = existingSecret)
                copiedSecretKey = newSecretKey
              }
            }

            previousPersistedSkills = updateSkillInDataStore(existingSkill, updatedSkill)

            // Atomically update by skill identity (not stale list index), preserving live
            // selection flags toggled concurrently.
            var conflictingSkill: Skill? = null
            var targetFound = false
            var publishedSkill = updatedSkill
            _skills.update { skillsList ->
              conflictingSkill = null
              targetFound = false
              val targetIndex = skillsList.indexOfFirst { isSameSkill(it, existingSkill) }
              if (targetIndex == -1) {
                skillsList
              } else {
                val conflict =
                  findConflictingSkill(normalizedNewName, skillsList, excludeSkill = existingSkill)
                if (conflict != null) {
                  conflictingSkill = conflict
                  skillsList
                } else {
                  targetFound = true
                  val current = skillsList[targetIndex]
                  publishedSkill = updatedSkill.copy {
                    this.selected = current.selected
                    this.userModifiedSelection = current.userModifiedSelection
                  }
                  skillsList.mapIndexed { i, s -> if (i == targetIndex) publishedSkill else s }
                }
              }
            }
            conflictingSkill?.let { conflict ->
              throw IllegalArgumentException(
                "A skill with a conflicting name ('${conflict.name}') already exists."
              )
            }
            check(targetFound) { "Skill '$oldName' no longer exists." }
            committedToSkills = true

            if (copiedSecretKey != null) {
              dataStoreRepository.deleteSecret(oldSecretKey)
            }
            publishedSkill
          } catch (t: Throwable) {
            if (!committedToSkills) {
              previousPersistedSkills?.let { prev ->
                runCatching { dataStoreRepository.setSkills(prev) }
              }
              copiedSecretKey?.let { key -> runCatching { dataStoreRepository.deleteSecret(key) } }
              allocatedDir?.let { dir -> runCatching { dir.deleteRecursively() } }
            }
            throw t
          }
        }
      }
    }
  }

  /** Loads the content of skill scripts from the local file system. */
  suspend fun loadSkillScriptsContent(skill: Skill): Map<String, String> {
    return withContext(Dispatchers.IO) {
      if (skill.importDirName.isEmpty()) {
        Log.d(TAG, "Skill ${skill.name} has no import directory, returning empty scripts.")
        return@withContext emptyMap()
      }

      val skillDir = context.filesDir.resolve(skill.importDirName)
      val scriptDir = File(skillDir, "scripts")

      if (!scriptDir.exists() || !scriptDir.isDirectory) {
        Log.w(TAG, "Script directory not found for skill ${skill.name}: ${scriptDir.path}")
        return@withContext emptyMap()
      }

      val scriptsContent = mutableMapOf<String, String>()
      for (file in scriptDir.listFiles() ?: emptyArray()) {
        if (file.isFile && (file.name.endsWith(".html") || file.name.endsWith(".js"))) {
          try {
            val content = file.readText()
            scriptsContent[file.name] = content
            Log.d(TAG, "Loaded script ${file.name} for skill ${skill.name}")
          } catch (e: Exception) {
            Log.e(TAG, "Error reading script file ${file.name} for skill ${skill.name}", e)
            scriptsContent[file.name] = "" // Use empty string on error
          }
        }
      }
      scriptsContent
    }
  }

  /** Deletes a specific script file associated with a locally imported skill. */
  fun deleteSkillScript(skill: Skill, scriptName: String) {
    if (skill.importDirName.isEmpty()) {
      Log.d(TAG, "Skill ${skill.name} is not locally imported, cannot delete script.")
      return
    }

    coroutineScope.launch {
      val skillDir = context.filesDir.resolve(skill.importDirName)
      val scriptDir = File(skillDir, "scripts")
      val scriptFile = File(scriptDir, scriptName)

      if (scriptFile.exists()) {
        try {
          if (scriptFile.delete()) {
            Log.d(TAG, "Successfully deleted script: ${scriptFile.path}")
          } else {
            Log.w(TAG, "Failed to delete script: ${scriptFile.path}")
          }
        } catch (e: Exception) {
          Log.e(TAG, "Error deleting script ${scriptFile.path}", e)
        }
      } else {
        Log.d(TAG, "Script file not found, ignoring delete: ${scriptFile.path}")
      }
    }
  }

  /** Checks if a skill with the given [skillName] is currently selected. */
  fun isSkillSelected(skillName: String): Boolean {
    return resolveSkill(_skills.value, skillName)?.selected == true
  }

  /**
   * Determines the origin [SkillSource] (builtin, featured, remote URL, local import) of [skill].
   */
  fun getSkillSource(skill: Skill, featuredSkills: List<AllowedSkill> = emptyList()): SkillSource {
    val isFeatured =
      skill.skillUrl.isNotEmpty() && featuredSkills.any { it.skillUrl == skill.skillUrl }
    return when {
      skill.builtIn -> SkillSource.BUILTIN
      isFeatured -> SkillSource.FEATURED
      skill.skillUrl.isNotEmpty() -> SkillSource.REMOTE_URL
      skill.importDirName.isNotEmpty() -> SkillSource.LOCAL_IMPORT
      else -> SkillSource.UNKNOWN
    }
  }

  /**
   * Generates a short 4-character hash to act as a stable ID. This solves the 100-character limit
   * for list logging in GA4 AND allows us to distinguish between different custom skills in
   * reports. Note: When we migrate to Cleancut or a similar service that doesn't have severe
   * character limits, we can drop the human-readable skill_name from setup events and rely purely
   * on this hash ID.
   */
  fun getSkillShortId(skill: Skill, featuredSkills: List<AllowedSkill> = emptyList()): String {
    val source = getSkillSource(skill, featuredSkills)
    val identifier =
      when (source) {
        SkillSource.BUILTIN,
        SkillSource.FEATURED -> skill.name
        SkillSource.LOCAL_IMPORT -> skill.importDirName
        else -> skill.skillUrl
      }
    if (identifier.isEmpty()) return "xxxx"

    val prefix =
      when (source) {
        SkillSource.BUILTIN -> "b_"
        SkillSource.FEATURED -> "f_"
        SkillSource.LOCAL_IMPORT -> "l_"
        else -> "c_"
      }

    return try {
      val digest = MessageDigest.getInstance("SHA-256")
      val hashBytes = digest.digest(identifier.toByteArray())
      val hexString = hashBytes.joinToString("") { "%02x".format(it) }
      prefix + hexString.take(4)
    } catch (e: Exception) {
      prefix + "fail"
    }
  }

  private fun getSkillLoggingParams(
    skill: Skill,
    featuredSkills: List<AllowedSkill> = emptyList(),
  ): Bundle {
    val source = getSkillSource(skill, featuredSkills)
    val skillName =
      if (source == SkillSource.BUILTIN || source == SkillSource.FEATURED) skill.name
      else "custom_skill"
    return Bundle().apply {
      putString("source", source.sourceName)
      putString("skill_name", skillName)
      putString("skill_id", getSkillShortId(skill, featuredSkills))
    }
  }

  private fun allocateSkillDestinationDir(): File {
    val skillsRoot = File(context.filesDir, "skills")
    while (true) {
      val candidate = File(skillsRoot, UUID.randomUUID().toString())
      if (!candidate.exists()) {
        return candidate
      }
    }
  }

  /**
   * Writes the `SKILL.md` content to disk. Note: Performs blocking disk I/O; must be called within
   * a [kotlinx.coroutines.Dispatchers.IO] context.
   */
  private fun writeSkillMd(
    skillMdFile: File,
    name: String,
    description: String,
    instructions: String,
  ) {
    Log.d(TAG, "Writing skill.md: ${skillMdFile.path}")
    val mdContent =
      """
    ---
    name: $name
    description: $description
    ---

    $instructions
    """
        .trimIndent()
    skillMdFile.writeText(mdContent)
  }

  /**
   * Saves script files to the skill's script directory on disk. Note: Performs blocking disk I/O;
   * must be called within a [kotlinx.coroutines.Dispatchers.IO] context.
   */
  private fun saveScripts(scriptDestDir: File, scriptsContent: Map<String, String>) {
    scriptDestDir.mkdirs() // Ensure directory exists

    // Clear existing files in the script directory
    scriptDestDir.listFiles()?.forEach { it.delete() }

    for ((scriptName, content) in scriptsContent) {
      val scriptFile = File(scriptDestDir, scriptName)
      Log.d(TAG, "Saving script: ${scriptFile.path}")
      try {
        scriptFile.writeText(content)
        Log.d(TAG, "Saved script: ${scriptFile.path}")
      } catch (e: Exception) {
        Log.e(TAG, "Error saving script ${scriptName} to ${scriptFile.path}", e)
      }
    }
  }

  /**
   * Updates an existing skill entry in the DataStore repository. Note: Performs blocking DataStore
   * reads/writes; must be called within a [kotlinx.coroutines.Dispatchers.IO] context.
   */
  private fun updateSkillInDataStore(existingSkill: Skill, updatedSkill: Skill): List<Skill> {
    val allSkills = dataStoreRepository.getAllSkills()
    val updatedList = allSkills.map { if (isSameSkill(it, existingSkill)) updatedSkill else it }
    dataStoreRepository.setSkills(updatedList)
    return allSkills
  }

  companion object {
    @VisibleForTesting
    internal fun isValidImportEntryName(entryName: String?): Boolean {
      return !entryName.isNullOrEmpty() &&
        entryName != "." &&
        entryName != ".." &&
        '/' !in entryName &&
        '\\' !in entryName &&
        '\u0000' !in entryName
    }

    /**
     * Converts the content of a skill.md file to a [Skill] proto.
     *
     * The expected format is:
     * ```
     * ---
     * name: name-of-the-skill
     * description: description of the skill
     * metadata:
     *   key: value
     * ---
     *
     * other instructions text
     * ```
     *
     * @return A [Pair] containing the parsed [Skill] proto (or null if errors occurred) and a list
     *   of error messages.
     */
    fun convertSkillMdToProto(
      mdContent: String,
      builtIn: Boolean,
      selected: Boolean,
      skillUrl: String = "",
      importDir: String = "",
    ): Pair<Skill?, List<String>> {
      val parts = mdContent.split("---")
      val errors = mutableListOf<String>()

      if (parts.size < 3) {
        errors.add("Invalid format: Expected at least two '---' sections.")
        return Pair(null, errors)
      }

      // Part 1: Header (index 1)
      val header = parts[1].trim()
      var name: String? = null
      var description: String? = null
      var requireSecret = false
      var requireSecretDescription = ""
      var homepage: String? = null

      var startMetadata = false
      for (line in header.lines()) {
        val trimmedLine = line.trim()
        if (trimmedLine == "metadata:") {
          startMetadata = true
          continue
        }
        if (!startMetadata) {
          when {
            trimmedLine.startsWith("name:") -> name = trimmedLine.substringAfter("name:").trim()
            trimmedLine.startsWith("description:") ->
              description = trimmedLine.substringAfter("description:").trim()
          }
        } else {
          when {
            trimmedLine.startsWith("require-secret:") ->
              requireSecret = trimmedLine.substringAfter("require-secret:").trim().toBoolean()
            trimmedLine.startsWith("require-secret-description:") ->
              requireSecretDescription =
                trimmedLine.substringAfter("require-secret-description:").trim()
            trimmedLine.startsWith("homepage:") ->
              homepage = trimmedLine.substringAfter("homepage:").trim()
          }
        }
      }

      if (name.isNullOrEmpty() || SkillIdentity.canonicalName(name).isEmpty()) {
        errors.add("Missing or empty 'name' in the header.")
      }
      if (description.isNullOrEmpty()) {
        errors.add("Missing or empty 'description' in the header.")
      }

      // Part 2: Instructions (index 2 onwards)
      val instructions = parts.drop(2).joinToString("---").trim()

      if (errors.isNotEmpty()) {
        return Pair(null, errors)
      }

      val skill =
        Skill.newBuilder()
          .setName(name!!)
          .setDescription(description!!)
          .setInstructions(instructions)
          .setBuiltIn(builtIn)
          .setSelected(selected)
          .setSkillUrl(skillUrl)
          .setRequireSecret(requireSecret)
          .setRequireSecretDescription(requireSecretDescription)
          .setHomepage(homepage ?: "")
          .setImportDirName(importDir)
          .build()

      return Pair(skill, emptyList())
    }

    /**
     * Reads and parses SKILL.md files from assets/skills directories to load all built-in skills.
     *
     * @param context The application context.
     * @param builtInSelectionMap A map of skill names to their selection state and whether they
     *   were user-modified.
     * @return A list of [Skill] protos representing the built-in skills.
     */
    fun loadBuiltInSkills(
      context: Context,
      builtInSelectionMap: Map<String, Pair<Boolean, Boolean>> = emptyMap(),
      defaultDisabledSkills: Set<String> = emptySet(),
    ): List<Skill> {
      val builtInSkills = mutableListOf<Skill>()
      try {
        val skillAssetDirs = context.assets.list("skills") ?: emptyArray()
        val skillDirNames = skillAssetDirs.map { it.substringBefore('/') }.distinct()
        for (dirName in skillDirNames) {
          val skillMdPath = "skills/$dirName/SKILL.md"
          try {
            context.assets.open(skillMdPath).use { inputStream ->
              val mdContent = inputStream.bufferedReader().use { it.readText() }
              val (skillProto, errors) =
                convertSkillMdToProto(
                  mdContent,
                  builtIn = true,
                  selected = true,
                  importDir = "assets/skills/$dirName",
                )
              if (errors.isNotEmpty()) {
                Log.w(TAG, "Error parsing asset skill $dirName: ${errors.joinToString(", ")}")
              } else {
                skillProto?.let {
                  // Apply the previous selection state if the user explicitly modified it,
                  // otherwise use the default selection state.
                  val defaultSelected = it.name !in defaultDisabledSkills
                  val (persistedSelected, userModified) =
                    builtInSelectionMap[it.name] ?: Pair(defaultSelected, false)
                  val selectedState = if (userModified) persistedSelected else defaultSelected
                  builtInSkills.add(
                    it
                      .toBuilder()
                      .setSelected(selectedState)
                      .setUserModifiedSelection(userModified)
                      .setInstallId(it.effectiveInstallId())
                      .build()
                  )
                  Log.d(TAG, "Added built-in skill: ${it.name}")
                }
              }
            }
          } catch (e: Exception) {
            Log.w(TAG, "SKILL.md not found or error reading for asset skill $dirName", e)
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "Error listing assets/skills", e)
      }
      return builtInSkills
    }
  }
}

fun getDisplayName(context: Context, uri: Uri): String {
  var name = ""
  try {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
      val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
      if (nameIndex != -1 && cursor.moveToFirst()) {
        name = cursor.getString(nameIndex)
      }
    }
  } catch (e: Exception) {
    // Ignore
  }
  return name.ifEmpty { uri.path?.substringAfterLast('/') ?: "Unknown" }
}
