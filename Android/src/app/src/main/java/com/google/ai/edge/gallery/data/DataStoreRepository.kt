/*
 * Copyright 2025 Google LLC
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

import androidx.datastore.core.DataStore
import com.google.ai.edge.gallery.proto.AccessTokenData
import com.google.ai.edge.gallery.proto.AsrSettingsProto
import com.google.ai.edge.gallery.proto.BenchmarkResult
import com.google.ai.edge.gallery.proto.BenchmarkResults
import com.google.ai.edge.gallery.proto.Cutout
import com.google.ai.edge.gallery.proto.CutoutCollection
import com.google.ai.edge.gallery.proto.ImportedModel
import com.google.ai.edge.gallery.proto.Settings
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.proto.Skills
import com.google.ai.edge.gallery.proto.SupplementaryModelFilterProto
import com.google.ai.edge.gallery.proto.Theme
import com.google.ai.edge.gallery.proto.TtsSettingsProto
import com.google.ai.edge.gallery.proto.UserData
import com.google.ai.edge.gallery.proto.copy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

interface DataStoreRepository {
  fun saveTextInputHistory(history: List<String>)

  fun readTextInputHistory(): List<String>

  fun saveTheme(theme: Theme)

  fun readTheme(): Theme

  /**
   * Saves the user's preference for whether Firebase Analytics data collection is enabled (`true`)
   * or disabled (`false`).
   *
   * Note that this preference is stored internally on the Settings proto as
   * `disable_firebase_analytics = !enabled`. This ensures that when the proto field is unset (its
   * default value being `false`), data collection remains enabled by default across new installs
   * and upgrades until explicitly toggled off by the user.
   *
   * @param enabled `true` to enable Firebase Analytics data collection; `false` to disable it.
   */
  fun saveFirebaseAnalytics(enabled: Boolean)

  /**
   * Reads that current setting for whether Firebase Analytics data collection is enabled.
   *
   * @return `true` if analytics is enabled or has not been explicitly disabled by the user; `false`
   *   otherwise.
   */
  fun readFirebaseAnalytics(): Boolean

  fun saveSecret(key: String, value: String)

  fun readSecret(key: String): String?

  fun deleteSecret(key: String)

  fun saveAccessTokenData(accessToken: String, refreshToken: String, expiresAt: Long)

  fun clearAccessTokenData()

  fun readAccessTokenData(): AccessTokenData?

  fun saveImportedModels(importedModels: List<ImportedModel>)

  fun readImportedModels(): List<ImportedModel>

  /**
   * Atomically updates the persisted [fileSize] of any imported model matching [fileName] whose
   * stored size is still unknown (`<= 0`).
   */
  suspend fun updateImportedModelFileSize(fileName: String, fileSize: Long) {}

  fun isTosAccepted(): Boolean

  fun acceptTos()

  fun isGemmaTermsOfUseAccepted(): Boolean

  fun acceptGemmaTermsOfUse()

  fun getHasRunTinyGarden(): Boolean

  fun setHasRunTinyGarden(hasRun: Boolean)

  fun addCutout(cutout: Cutout)

  fun getAllCutouts(): List<Cutout>

  fun setCutout(newCutout: Cutout)

  fun setCutouts(cutouts: List<Cutout>)

  fun setHasSeenBenchmarkComparisonHelp(seen: Boolean)

  fun getHasSeenBenchmarkComparisonHelp(): Boolean

  fun addBenchmarkResult(result: BenchmarkResult)

  fun getAllBenchmarkResults(): List<BenchmarkResult>

  fun deleteBenchmarkResult(index: Int)

  /** Saves TTS settings to persistent DataStore storage. */
  suspend fun saveTtsSettings(ttsSettings: TtsSettingsProto) {}

  /** Reads persisted TTS settings from DataStore. */
  fun readTtsSettings(): TtsSettingsProto = TtsSettingsProto.getDefaultInstance()

  /** Saves ASR settings to persistent DataStore storage. */
  suspend fun saveAsrSettings(asrSettings: AsrSettingsProto) {}

  /** Reads persisted ASR settings from DataStore. */
  suspend fun readAsrSettings(): AsrSettingsProto = AsrSettingsProto.getDefaultInstance()

  /** Saves the modality filter chosen on the Model Manager's Supplementary tab. */
  suspend fun saveSupplementaryModelFilter(filter: SupplementaryModelFilterProto) {}

  /** Reads the persisted modality filter of the Model Manager's Supplementary tab. */
  suspend fun readSupplementaryModelFilter(): SupplementaryModelFilterProto =
    SupplementaryModelFilterProto.SUPPLEMENTARY_MODEL_FILTER_UNSPECIFIED

  fun addSkill(skill: Skill)

  fun setSkills(skills: List<Skill>)

  fun setSkillSelected(skill: Skill, selected: Boolean)

  fun setAllSkillsSelected(selected: Boolean)

  fun getAllSkills(): List<Skill>

  fun deleteSkill(name: String)

  suspend fun deleteSkills(names: Set<String>)

  /** Records that a promo with the specified ID has been viewed. */
  fun addViewedPromoId(promoId: String)

  /** Removes a viewed promo record. */
  fun removeViewedPromoId(promoId: String)

  /** Returns whether a promo with the specified ID has been viewed. */
  fun hasViewedPromo(promoId: String): Boolean

  /** Saves whether automatic context compaction is enabled for the specified [taskId]. */
  fun saveAutoContextCompact(taskId: String, enabled: Boolean)

  /** Returns whether automatic context compaction is enabled for the specified [taskId]. */
  fun readAutoContextCompact(taskId: String): Boolean

  /** Saves whether the live inference metrics banner is visible for the specified [taskId]. */
  fun saveShowLiveMetrics(taskId: String, visible: Boolean)

  /** Returns whether the live inference metrics banner is visible for the specified [taskId]. */
  fun readShowLiveMetrics(taskId: String): Boolean

  /**
   * Saves [modelName] as the main model last launched from the model selection screen of the task
   * [taskId].
   */
  suspend fun saveLastMainModel(taskId: String, modelName: String)

  /** Returns the name of the main model last launched for each task, by task id. */
  suspend fun readLastMainModels(): Map<String, String>
}

/** Repository for managing data using Proto DataStore. */
class DefaultDataStoreRepository(
  private val dataStore: DataStore<Settings>,
  private val userDataDataStore: DataStore<UserData>,
  private val cutoutDataStore: DataStore<CutoutCollection>,
  private val benchmarkResultsDataStore: DataStore<BenchmarkResults>,
  private val skillsDataStore: DataStore<Skills>,
) : DataStoreRepository {
  override fun saveTextInputHistory(history: List<String>) {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().clearTextInputHistory().addAllTextInputHistory(history).build()
      }
    }
  }

  override fun readTextInputHistory(): List<String> {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.textInputHistoryList
    }
  }

  override fun saveTheme(theme: Theme) {
    runBlocking {
      dataStore.updateData { settings -> settings.toBuilder().setTheme(theme).build() }
    }
  }

  override fun readTheme(): Theme {
    return runBlocking {
      val settings = dataStore.data.first()
      val curTheme = settings.theme
      // Use "auto" as the default theme.
      if (curTheme == Theme.THEME_UNSPECIFIED) Theme.THEME_AUTO else curTheme
    }
  }

  /**
   * Persists the inverted value (`!enabled`) into `settings.disableFirebaseAnalytics` within proto
   * DataStore.
   */
  override fun saveFirebaseAnalytics(enabled: Boolean) {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().setDisableFirebaseAnalytics(!enabled).build()
      }
    }
  }

  /**
   * Reads `settings.disableFirebaseAnalytics` from proto DataStore and returns the inverted value
   * so that `false` (default uninitialized value) evaluates to `true` (enabled).
   */
  override fun readFirebaseAnalytics(): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      !settings.disableFirebaseAnalytics
    }
  }

  override fun saveSecret(key: String, value: String) {
    runBlocking {
      userDataDataStore.updateData { userData ->
        userData.toBuilder().putSecrets(key, value).build()
      }
    }
  }

  override fun readSecret(key: String): String? {
    return runBlocking { userDataDataStore.data.first().secretsMap[key] }
  }

  override fun deleteSecret(key: String) {
    runBlocking {
      userDataDataStore.updateData { userData -> userData.toBuilder().removeSecrets(key).build() }
    }
  }

  override fun saveAccessTokenData(accessToken: String, refreshToken: String, expiresAt: Long) {
    runBlocking {
      // Clear the entry in old data store.
      dataStore.updateData { settings ->
        settings.toBuilder().setAccessTokenData(AccessTokenData.getDefaultInstance()).build()
      }

      userDataDataStore.updateData { userData ->
        userData
          .toBuilder()
          .setAccessTokenData(
            AccessTokenData.newBuilder()
              .setAccessToken(accessToken)
              .setRefreshToken(refreshToken)
              .setExpiresAtMs(expiresAt)
              .build()
          )
          .build()
      }
    }
  }

  override fun clearAccessTokenData() {
    runBlocking {
      dataStore.updateData { settings -> settings.toBuilder().clearAccessTokenData().build() }
      userDataDataStore.updateData { userData ->
        userData.toBuilder().clearAccessTokenData().build()
      }
    }
  }

  override fun readAccessTokenData(): AccessTokenData? {
    return runBlocking {
      val userData = userDataDataStore.data.first()
      userData.accessTokenData
    }
  }

  override fun saveImportedModels(importedModels: List<ImportedModel>) {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().clearImportedModel().addAllImportedModel(importedModels).build()
      }
    }
  }

  override fun readImportedModels(): List<ImportedModel> {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.importedModelList
    }
  }

  override suspend fun updateImportedModelFileSize(fileName: String, fileSize: Long) {
    if (fileSize <= 0L) return
    dataStore.updateData { settings ->
      var changed = false
      val updated =
        settings.importedModelList.map { entry ->
          if (entry.fileName == fileName && entry.fileSize <= 0L) {
            changed = true
            entry.toBuilder().setFileSize(fileSize).build()
          } else {
            entry
          }
        }
      if (changed) {
        settings.toBuilder().clearImportedModel().addAllImportedModel(updated).build()
      } else {
        settings
      }
    }
  }

  override fun isTosAccepted(): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.isTosAccepted
    }
  }

  override fun acceptTos() {
    runBlocking {
      dataStore.updateData { settings -> settings.toBuilder().setIsTosAccepted(true).build() }
    }
  }

  override fun isGemmaTermsOfUseAccepted(): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.isGemmaTermsAccepted
    }
  }

  override fun acceptGemmaTermsOfUse() {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().setIsGemmaTermsAccepted(true).build()
      }
    }
  }

  override fun getHasRunTinyGarden(): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.hasRunTinyGarden
    }
  }

  override fun setHasRunTinyGarden(hasRun: Boolean) {
    runBlocking {
      dataStore.updateData { settings -> settings.toBuilder().setHasRunTinyGarden(hasRun).build() }
    }
  }

  override fun addCutout(cutout: Cutout) {
    runBlocking {
      cutoutDataStore.updateData { cutouts -> cutouts.toBuilder().addCutout(cutout).build() }
    }
  }

  override fun getAllCutouts(): List<Cutout> {
    return runBlocking { cutoutDataStore.data.first().cutoutList }
  }

  override fun setCutout(newCutout: Cutout) {
    runBlocking {
      cutoutDataStore.updateData { cutouts ->
        var index = -1
        for (i in 0..<cutouts.cutoutCount) {
          val cutout = cutouts.cutoutList.get(i)
          if (cutout.id == newCutout.id) {
            index = i
            break
          }
        }
        if (index >= 0) {
          cutouts.toBuilder().setCutout(index, newCutout).build()
        } else {
          cutouts
        }
      }
    }
  }

  override fun setCutouts(cutouts: List<Cutout>) {
    runBlocking {
      cutoutDataStore.updateData { CutoutCollection.newBuilder().addAllCutout(cutouts).build() }
    }
  }

  override fun setHasSeenBenchmarkComparisonHelp(seen: Boolean) {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().setHasSeenBenchmarkComparisonHelp(seen).build()
      }
    }
  }

  override fun getHasSeenBenchmarkComparisonHelp(): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.hasSeenBenchmarkComparisonHelp
    }
  }

  override fun addBenchmarkResult(result: BenchmarkResult) {
    runBlocking {
      benchmarkResultsDataStore.updateData { results ->
        results.toBuilder().addResult(0, result).build()
      }
    }
  }

  override fun getAllBenchmarkResults(): List<BenchmarkResult> {
    return runBlocking { benchmarkResultsDataStore.data.first().resultList }
  }

  override fun deleteBenchmarkResult(index: Int) {
    runBlocking {
      benchmarkResultsDataStore.updateData { results ->
        val newResults = results.toBuilder().removeResult(index).build()
        newResults
      }
    }
  }

  override suspend fun saveTtsSettings(ttsSettings: TtsSettingsProto) {
    dataStore.updateData { settings -> settings.toBuilder().setTtsSettings(ttsSettings).build() }
  }

  override fun readTtsSettings(): TtsSettingsProto {
    return runBlocking { dataStore.data.first().ttsSettings }
  }

  override suspend fun saveAsrSettings(asrSettings: AsrSettingsProto) {
    dataStore.updateData { settings -> settings.toBuilder().setAsrSettings(asrSettings).build() }
  }

  override suspend fun readAsrSettings(): AsrSettingsProto = dataStore.data.first().asrSettings

  override suspend fun saveSupplementaryModelFilter(filter: SupplementaryModelFilterProto) {
    dataStore.updateData { settings ->
      settings.toBuilder().setSupplementaryModelFilter(filter).build()
    }
  }

  override suspend fun readSupplementaryModelFilter(): SupplementaryModelFilterProto =
    dataStore.data.first().supplementaryModelFilter

  override fun addSkill(skill: Skill) {
    runBlocking {
      skillsDataStore.updateData { skills ->
        val newSkills = buildList {
          add(skill)
          addAll(skills.skillList)
        }
        skills.toBuilder().clearSkill().addAllSkill(newSkills).build()
      }
    }
  }

  override fun setSkills(skills: List<Skill>) {
    runBlocking {
      skillsDataStore.updateData { curSkills ->
        curSkills.toBuilder().clearSkill().addAllSkill(skills).build()
      }
    }
  }

  override fun setSkillSelected(skill: Skill, selected: Boolean) {
    runBlocking {
      skillsDataStore.updateData { skills ->
        val newSkills =
          skills.skillList.map { curSkill ->
            if (curSkill.name == skill.name) {
              curSkill.toBuilder().setSelected(selected).setUserModifiedSelection(true).build()
            } else {
              curSkill
            }
          }
        Skills.newBuilder().addAllSkill(newSkills).build()
      }
    }
  }

  override fun setAllSkillsSelected(selected: Boolean) {
    runBlocking {
      skillsDataStore.updateData { skills ->
        val newSkills =
          skills.skillList.map { curSkill ->
            curSkill.toBuilder().setSelected(selected).setUserModifiedSelection(true).build()
          }
        Skills.newBuilder().addAllSkill(newSkills).build()
      }
    }
  }

  override fun getAllSkills(): List<Skill> {
    return runBlocking { skillsDataStore.data.first().skillList }
  }

  override fun deleteSkill(name: String) {
    runBlocking {
      skillsDataStore.updateData { skills ->
        val newSkills = skills.skillList.filter { it.name != name }
        Skills.newBuilder().addAllSkill(newSkills).build()
      }
    }
  }

  override suspend fun deleteSkills(names: Set<String>) {
    skillsDataStore.updateData { skills ->
      val newSkills = skills.skillList.filter { it.name !in names }
      skills.toBuilder().clearSkill().addAllSkill(newSkills).build()
    }
  }

  override fun addViewedPromoId(promoId: String) {
    runBlocking {
      dataStore.updateData { settings ->
        if (settings.viewedPromoIdList.contains(promoId)) {
          settings
        } else {
          settings.toBuilder().addViewedPromoId(promoId).build()
        }
      }
    }
  }

  override fun removeViewedPromoId(promoId: String) {
    runBlocking {
      dataStore.updateData { settings ->
        val newList = settings.viewedPromoIdList.filter { it != promoId }
        settings.toBuilder().clearViewedPromoId().addAllViewedPromoId(newList).build()
      }
    }
  }

  override fun hasViewedPromo(promoId: String): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.viewedPromoIdList.contains(promoId)
    }
  }

  override fun saveAutoContextCompact(taskId: String, enabled: Boolean) {
    runBlocking {
      dataStore.updateData { settings ->
        settings.toBuilder().putAutoContextCompactByTask(taskId, enabled).build()
      }
    }
  }

  override fun readAutoContextCompact(taskId: String): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.autoContextCompactByTaskMap[taskId] ?: false
    }
  }

  override fun saveShowLiveMetrics(taskId: String, visible: Boolean) {
    runBlocking {
      dataStore.updateData { settings -> settings.copy { showLiveMetricsByTask[taskId] = visible } }
    }
  }

  override fun readShowLiveMetrics(taskId: String): Boolean {
    return runBlocking {
      val settings = dataStore.data.first()
      settings.showLiveMetricsByTaskMap[taskId] ?: false
    }
  }

  override suspend fun saveLastMainModel(taskId: String, modelName: String) {
    dataStore.updateData { settings -> settings.copy { lastMainModelByTask[taskId] = modelName } }
  }

  override suspend fun readLastMainModels(): Map<String, String> =
    dataStore.data.first().lastMainModelByTaskMap
}
