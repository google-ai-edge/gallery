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

package com.google.ai.edge.gallery.ui.modelmanager

import androidx.compose.material3.rememberModalBottomSheetState
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.common.logButtonClick
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.DeepLinkSource
import com.google.ai.edge.gallery.data.GalleryDeepLink
import com.google.ai.edge.gallery.data.GalleryDeepLinkTarget
import com.google.ai.edge.gallery.data.ImportOrigin
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.ModelManagerEntry
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.OssModelImportLogger
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.supportModelBenchmark
import com.google.ai.edge.gallery.huggingface.extractHfUrlInfo
import com.google.ai.edge.gallery.huggingface.getCompatibleDeviceModelFiles
import com.google.ai.edge.gallery.huggingface.getDeviceTotalRamBytes
import com.google.ai.edge.gallery.proto.HfModelItemProto
import com.google.ai.edge.gallery.proto.ImportedModel
import com.google.ai.edge.gallery.ui.common.TaskIcon
import com.google.ai.edge.gallery.ui.common.isHttpOrHttps
import com.google.ai.edge.gallery.ui.common.modelitem.ModelItem
import com.google.ai.edge.gallery.ui.common.tos.TosViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "AGGlobalMM"
private const val FOCUS_HIGHLIGHT_DURATION_MS = 1500L

private data class PendingModelImport(
  val uri: Uri,
  val origin: ImportOrigin,
  val info: ImportedModel? = null,
)

private data class ModelDetailsContext(
  val model: HfModelItemProto,
  val origin: ImportOrigin,
  val requestedTaskSlug: String? = null,
  val query: String? = null,
  val deepLinkSource: DeepLinkSource? = null,
)

private data class ModelFocusRequest(
  val modelName: String,
  val openTryIt: Boolean = false,
  val requestId: Int = 0,
) {
  companion object {
    val Saver =
      listSaver<ModelFocusRequest?, Any>(
        save = {
          if (it == null) emptyList() else listOf(it.modelName, it.openTryIt, it.requestId)
        },
        restore = { list ->
          if (list.size >= 2) {
            ModelFocusRequest(
              modelName = list[0] as String,
              openTryIt = list[1] as Boolean,
              requestId = (list.getOrNull(2) as? Int) ?: 0,
            )
          } else {
            null
          }
        },
      )
  }
}

private sealed interface MainModelListItem {
  val key: String
  val modelName: String?
    get() = null

  data class BuiltInModel(val model: Model) : MainModelListItem {
    override val key: String = model.name
    override val modelName: String = model.name
  }

  data object ImportedModelsHeader : MainModelListItem {
    override val key: String = "imported_models_label"
  }

  data class ImportedModel(val model: Model) : MainModelListItem {
    override val key: String = model.name
    override val modelName: String = model.name
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalModelManager(
  viewModel: ModelManagerViewModel,
  navigateUp: () -> Unit,
  onModelSelected: (Task, Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  modifier: Modifier = Modifier,
  tosViewModel: TosViewModel? = null,
  entry: ModelManagerEntry = ModelManagerEntry.Default,
  supplementaryModelsViewModel: SupplementaryModelsViewModel? = null,
  onOpenTask: ((taskId: String, modelName: String, query: String?) -> Unit)? = null,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // The UI state is replaced several times a second while a model downloads. Only read the fields
  // this screen needs through derivedStateOf so download progress doesn't recompose the whole
  // screen. Each ModelItem observes its own download status.
  val modelImportingUpdateTrigger by remember {
    derivedStateOf { uiState.modelImportingUpdateTrigger }
  }
  val allTasks by remember { derivedStateOf(referentialEqualityPolicy()) { uiState.tasks } }
  val loadingModelAllowlist by remember { derivedStateOf { uiState.loadingModelAllowlist } }
  val supplementaryModels by remember {
    derivedStateOf(referentialEqualityPolicy()) { uiState.supplementaryModels }
  }
  val speechSupplementaryModelsCount by remember {
    derivedStateOf { countSpeechSupplementaryModels(uiState.supplementaryModels) }
  }
  val builtInModels = remember { mutableStateListOf<Model>() }
  val importedModels = remember { mutableStateListOf<Model>() }
  val taskCandidates = remember { mutableStateListOf<Task>() }
  var modelForTaskCandidate by remember { mutableStateOf<Model?>(null) }
  var showTaskSelectorBottomSheet by remember { mutableStateOf(false) }
  var showImportModelSheet by remember { mutableStateOf(false) }
  var showHfExploreScreen by remember { mutableStateOf(false) }
  var showHuggingFaceUrlDialog by remember { mutableStateOf(false) }
  var huggingFaceUrlInput by remember { mutableStateOf("") }
  var showUnsupportedModelDialog by remember { mutableStateOf(false) }
  var unsupportedModelErrorMessage by remember { mutableStateOf("") }
  var pendingModelImport by remember { mutableStateOf<PendingModelImport?>(null) }
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var showImportDialog by remember { mutableStateOf(false) }
  var showImportingDialog by remember { mutableStateOf(false) }
  var modelDetailsContext by remember { mutableStateOf<ModelDetailsContext?>(null) }
  var isLoadingModelCardDetails by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val listState = rememberLazyListState()
  val snackbarHostState = remember { SnackbarHostState() }
  val modelItemExpandedStates = remember { mutableStateMapOf<String, Boolean>() }
  var selectedTab by remember { mutableStateOf(ModelManagerTab.MAIN) }
  var pendingFocus by
    rememberSaveable(stateSaver = ModelFocusRequest.Saver) {
      mutableStateOf<ModelFocusRequest?>(null)
    }
  var nextFocusRequestId by rememberSaveable { mutableIntStateOf(0) }
  var activeRepoDetailsRequestId by remember { mutableIntStateOf(0) }
  var isCompositionActive by remember { mutableStateOf(true) }
  DisposableEffect(Unit) {
    isCompositionActive = true
    onDispose { isCompositionActive = false }
  }
  var highlightedModelName by remember { mutableStateOf<String?>(null) }
  val supplementaryUiState =
    supplementaryModelsViewModel?.uiState?.collectAsStateWithLifecycle()?.value
  val supplementaryModelCount =
    supplementaryUiState?.visibleModelCount ?: speechSupplementaryModelsCount
  val supplementaryActions =
    rememberSupplementaryModelsActions(
      supplementaryModelsViewModel = supplementaryModelsViewModel,
      modelManagerViewModel = viewModel,
    )

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    viewModel.refreshSupplementaryStatuses()
    supplementaryModelsViewModel?.refreshOnResume()
  }

  val processModelUri: (Uri, Boolean, ImportOrigin) -> Unit = { uri, isWebImport, origin ->
    validateAndProcessModelUri(
      uri = uri,
      context = context,
      isWebImport = isWebImport,
      onUnsupportedModelError = { errorMessage ->
        unsupportedModelErrorMessage = errorMessage
        showUnsupportedModelDialog = true
      },
      onValidModelUri = { validUri ->
        pendingModelImport = PendingModelImport(uri = validUri, origin = origin)
        showImportDialog = true
      },
    )
  }

  fun requestFocus(modelName: String, openTryIt: Boolean = false, source: DeepLinkSource? = null) {
    val isDownloaded =
      viewModel.uiState.value.modelDownloadStatus[modelName]?.status ==
        ModelDownloadStatusType.SUCCEEDED
    if (!openTryIt && !isDownloaded && source != null) {
      viewModel.registerDeepLinkDownloadSource(
        modelName = modelName,
        source = source.toImportSource(),
      )
    }
    nextFocusRequestId += 1
    pendingFocus =
      ModelFocusRequest(
        modelName = modelName,
        openTryIt = openTryIt,
        requestId = nextFocusRequestId,
      )
  }

  fun applyResolvedCatalogTarget(target: GalleryDeepLinkTarget) {
    when (target) {
      is GalleryDeepLinkTarget.OpenModelManager -> {
        val focusEntry = target.entry as? ModelManagerEntry.FocusModel ?: return
        showHfExploreScreen = false
        requestFocus(
          modelName = focusEntry.modelName,
          openTryIt = focusEntry.openTryIt,
          source = focusEntry.source,
        )
      }
      is GalleryDeepLinkTarget.OpenTask -> {
        showHfExploreScreen = false
        requestFocus(modelName = target.modelName, openTryIt = false)
        if (onOpenTask != null) {
          onOpenTask(target.taskId, target.modelName, target.query)
        } else {
          val task = viewModel.uiState.value.tasks.firstOrNull { it.id == target.taskId }
          val model = viewModel.getModelByName(target.modelName)
          if (task != null && model != null) {
            onModelSelected(task, model)
          }
        }
      }
    }
  }

  fun handleSelectedModelFileUrl(
    fileUrl: String,
    origin: ImportOrigin,
    requestedTaskSlug: String? = null,
    query: String? = null,
    deepLinkSource: DeepLinkSource? = null,
  ) {
    val currentState = viewModel.uiState.value
    val resolvedTarget =
      GalleryDeepLink.resolveModelImportTarget(
        rawImportUrl = fileUrl,
        requestedTaskSlug = requestedTaskSlug,
        query = query,
        source = deepLinkSource,
        models = viewModel.getAllModels(),
        tasks = currentState.tasks,
        downloadStatuses = currentState.modelDownloadStatus,
      )
    when (resolvedTarget) {
      is GalleryDeepLinkTarget.OpenTask -> applyResolvedCatalogTarget(resolvedTarget)
      is GalleryDeepLinkTarget.OpenModelManager -> {
        when (val resolvedEntry = resolvedTarget.entry) {
          is ModelManagerEntry.FocusModel -> applyResolvedCatalogTarget(resolvedTarget)
          is ModelManagerEntry.ImportDirectFile ->
            processModelUri(resolvedEntry.url.toUri(), /* isWebImport= */ true, origin)
          else -> processModelUri(fileUrl.toUri(), /* isWebImport= */ true, origin)
        }
      }
    }
  }

  fun openHuggingFaceRepoDetails(
    modelId: String,
    origin: ImportOrigin,
    requestedTaskSlug: String? = null,
    query: String? = null,
    deepLinkSource: DeepLinkSource? = null,
  ) {
    val requestId = ++activeRepoDetailsRequestId
    isLoadingModelCardDetails = true
    viewModel.fetchModelDetails(modelId) { detailedModel ->
      if (!isCompositionActive || requestId != activeRepoDetailsRequestId) {
        return@fetchModelDetails
      }
      isLoadingModelCardDetails = false
      if (detailedModel != null) {
        val compatibleFiles =
          detailedModel.getCompatibleDeviceModelFiles(getDeviceTotalRamBytes(context))
        val currentState = viewModel.uiState.value
        val existingTarget =
          GalleryDeepLink.resolveExistingSingleFileRepo(
            modelId = detailedModel.id,
            compatibleFileNames = compatibleFiles,
            requestedTaskSlug = requestedTaskSlug,
            query = query,
            source = deepLinkSource,
            models = viewModel.getAllModels(),
            tasks = currentState.tasks,
            downloadStatuses = currentState.modelDownloadStatus,
          )
        if (existingTarget != null) {
          applyResolvedCatalogTarget(existingTarget)
        } else {
          modelDetailsContext =
            ModelDetailsContext(
              model = detailedModel,
              origin = origin,
              requestedTaskSlug = requestedTaskSlug,
              query = query,
              deepLinkSource = deepLinkSource,
            )
        }
      } else {
        unsupportedModelErrorMessage =
          getErrorMessage(context, R.string.could_not_fetch_model_details, modelId)
        showUnsupportedModelDialog = true
      }
    }
  }

  val handleImportUrl: (String) -> Unit = { rawUrl: String ->
    val url = rawUrl.trim()
    if (url.isNotEmpty()) {
      val origin = ImportOrigin(source = OssModelImportLogger.Source.HF_URL)
      showHuggingFaceUrlDialog = false
      val urlInfo = extractHfUrlInfo(url)
      val targetModelId = urlInfo.modelId
      when {
        urlInfo.isDirectModelFile -> handleSelectedModelFileUrl(fileUrl = url, origin = origin)
        targetModelId != null ->
          openHuggingFaceRepoDetails(modelId = targetModelId, origin = origin)
        else -> processModelUri(url.toUri(), /* isWebImport= */ true, origin)
      }
    }
  }

  // Consumes the deep-link entry once. Each deep link navigates to a new back stack entry with
  // its own saved state, so this survives configuration changes without blocking a later deep link.
  var isEntryHandled by rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(entry) {
    if (entry == ModelManagerEntry.Default || isEntryHandled) {
      return@LaunchedEffect
    }
    isEntryHandled = true
    when (entry) {
      ModelManagerEntry.Default -> Unit
      is ModelManagerEntry.ImportDirectFile -> {
        processModelUri(
          entry.url.toUri(),
          /* isWebImport= */ true,
          ImportOrigin(
            source = entry.source?.toImportSource() ?: OssModelImportLogger.Source.HF_URL
          ),
        )
      }
      is ModelManagerEntry.ImportHuggingFaceRepo -> {
        openHuggingFaceRepoDetails(
          modelId = entry.modelId,
          origin =
            ImportOrigin(
              source = entry.source?.toImportSource() ?: OssModelImportLogger.Source.HF_URL
            ),
          requestedTaskSlug = entry.requestedTaskSlug,
          query = entry.query,
          deepLinkSource = entry.source,
        )
      }
      is ModelManagerEntry.FocusModel -> {
        requestFocus(
          modelName = entry.modelName,
          openTryIt = entry.openTryIt,
          source = entry.source,
        )
      }
    }
  }

  val filePickerLauncher: ActivityResultLauncher<Intent> =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
      if (result.resultCode == Activity.RESULT_OK) {
        result.data?.data?.let { uri ->
          processModelUri(
            uri,
            /* isWebImport= */ false,
            ImportOrigin(source = OssModelImportLogger.Source.LOCAL_FILE),
          )
        } ?: run { Log.d(TAG, "No file selected or URI is null.") }
      } else {
        Log.d(TAG, "File picking cancelled.")
      }
    }

  LaunchedEffect(modelImportingUpdateTrigger, allTasks, supplementaryModels) {
    val allowlistModels = viewModel.allowlistModels
    val allowlistOrderMap = allowlistModels.withIndex().associate { it.value.name to it.index }

    val sortedModels =
      (viewModel.getAllModels() + supplementaryModels.filter { it.modelType == ModelType.TRACKING })
        // Filter to include only top-level models (those without a parent).
        .filter { !it.isVariant }
        .distinctBy { it.name }
        .sortedWith(
          compareBy<Model> { model ->
              // Sort by the index in allowlistModels. Models not in the allowlist come last.
              allowlistOrderMap[model.name] ?: Int.MAX_VALUE
            }
            .thenBy { model ->
              // If not in the allowlist, sort by their display names.
              model.displayName.ifEmpty { model.name }
            }
        )
    builtInModels.clear()
    builtInModels.addAll(sortedModels.filter { !it.downloadInfo.imported })
    importedModels.clear()
    importedModels.addAll(sortedModels.filter { it.downloadInfo.imported })
  }

  // Calculate model variants by grouping models with a parentModelName.
  val modelVariants by
    remember(modelImportingUpdateTrigger, allTasks) {
      derivedStateOf {
        val allModels = allTasks.flatMap { it.models }.distinct()
        allModels.filter { it.isVariant }.groupBy { it.hierarchy.parentModelName.orEmpty() }
      }
    }

  val mainListItems by remember {
    derivedStateOf {
      buildList {
        for (model in builtInModels) {
          add(MainModelListItem.BuiltInModel(model))
        }
        if (importedModels.isNotEmpty()) {
          add(MainModelListItem.ImportedModelsHeader)
          for (model in importedModels) {
            add(MainModelListItem.ImportedModel(model))
          }
        }
      }
    }
  }

  LaunchedEffect(pendingFocus, mainListItems, loadingModelAllowlist) {
    val request = pendingFocus ?: return@LaunchedEffect
    val targetModel = viewModel.getModelByName(request.modelName)
    val rowModelName =
      targetModel?.hierarchy?.parentModelName?.takeIf { it.isNotEmpty() } ?: request.modelName
    val targetLazyIndex = mainListItems.indexOfFirst { it.modelName == rowModelName }
    if (targetLazyIndex < 0) {
      if (!loadingModelAllowlist && allTasks.isNotEmpty() && targetModel == null) {
        pendingFocus = null
      }
      return@LaunchedEffect
    }
    val targetItem = mainListItems[targetLazyIndex]

    selectedTab = ModelManagerTab.MAIN
    if (targetItem is MainModelListItem.BuiltInModel) {
      modelItemExpandedStates[rowModelName] = true
    }
    highlightedModelName = request.modelName

    // Wait one frame for the MAIN tab switch and expanded card state to compose before scrolling.
    withFrameNanos {}
    listState.scrollToItem(targetLazyIndex)
    // Wait one frame after jumping to targetLazyIndex so visibleItemsInfo reflects its laid-out
    // height before computing the centering scroll offset.
    withFrameNanos {}
    val layoutInfo = listState.layoutInfo
    val viewportHeight =
      (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).coerceAtLeast(0)
    val itemHeight =
      layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetLazyIndex }?.size ?: 0
    if (viewportHeight > itemHeight && itemHeight > 0) {
      listState.scrollToItem(
        index = targetLazyIndex,
        scrollOffset = -((viewportHeight - itemHeight) / 2),
      )
    }

    if (request.openTryIt && targetModel != null) {
      val tasksForModel = viewModel.getTasksForModel(targetModel.name)
      if (tasksForModel.isNotEmpty()) {
        // Wait for any active navigation enter transition to finish (NavHost promotes this
        // destination's lifecycle to RESUMED on transition completion; in-screen focus requests
        // are already RESUMED and proceed immediately with zero delay).
        lifecycleOwner.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        taskCandidates.clear()
        taskCandidates.addAll(tasksForModel)
        modelForTaskCandidate = targetModel
        showTaskSelectorBottomSheet = true
      }
    }

    // Clear pending focus state only after suspension points complete so LaunchedEffect is not
    // self-cancelled mid-scroll.
    pendingFocus = null
  }

  LaunchedEffect(highlightedModelName) {
    val activeHighlight = highlightedModelName ?: return@LaunchedEffect
    delay(FOCUS_HIGHLIGHT_DURATION_MS)
    if (highlightedModelName == activeHighlight) {
      highlightedModelName = null
    }
  }

  val handleClickModel: (Model) -> Unit = { model ->
    val tasksForModel = viewModel.getTasksForModel(model.name)
    when {
      // If there is only one task for the model, navigate to the model directly.
      tasksForModel.size == 1 -> {
        onModelSelected(tasksForModel[0], model)
      }
      // If there are multiple tasks for the model, show a bottom sheet for the user to choose which
      // task to use.
      tasksForModel.size > 1 -> {
        taskCandidates.clear()
        taskCandidates.addAll(tasksForModel)
        modelForTaskCandidate = model
        showTaskSelectorBottomSheet = true
      }
    }
  }

  // Handle system's edge swipe.
  BackHandler { navigateUp() }

  Scaffold(
    modifier = modifier,
    topBar = {
      CenterAlignedTopAppBar(
        title = {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Icon(
                Icons.AutoMirrored.Rounded.ListAlt,
                modifier = Modifier.size(20.dp),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
              )
              val totalModelCount =
                builtInModels.size + importedModels.size + supplementaryModelCount
              Text(
                text = stringResource(R.string.model_manager_models_count_title, totalModelCount),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
              )
            }
          }
        },
        // The "action" component at the right.
        actions = {
          IconButton(onClick = { navigateUp() }) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = stringResource(R.string.cd_close_icon),
              tint = MaterialTheme.colorScheme.onSurface,
            )
          }
        },
        modifier = modifier,
      )
    },
    floatingActionButton = {
      val showImportFab = selectedTab == ModelManagerTab.MAIN
      if (showImportFab) {
        // A floating action button to show "import model" bottom sheet.
        val cdImportModelFab = stringResource(R.string.cd_import_model_button)
        SmallFloatingActionButton(
          onClick = { showImportModelSheet = true },
          containerColor = MaterialTheme.colorScheme.secondaryContainer,
          contentColor = MaterialTheme.colorScheme.secondary,
          modifier = Modifier.semantics { contentDescription = cdImportModelFab },
        ) {
          Icon(Icons.Filled.Add, contentDescription = null)
        }
      }
    },
  ) { innerPadding ->
    Box() {
      Column(
        modifier =
          Modifier.background(MaterialTheme.colorScheme.surfaceContainer)
            .fillMaxWidth()
            .padding(top = innerPadding.calculateTopPadding())
      ) {
        PrimaryTabRow(
          selectedTabIndex = selectedTab.ordinal,
          containerColor = Color.Transparent,
        ) {
          val mainCount = builtInModels.size + importedModels.size
          val suppCount = supplementaryModelCount
          Tab(
            selected = selectedTab == ModelManagerTab.MAIN,
            onClick = {
              if (selectedTab != ModelManagerTab.MAIN) {
                Log.d(TAG, "Analytics: button_clicked, event_type=model_manager_tab_main")
                logButtonClick("model_manager_tab_main")
              }
              selectedTab = ModelManagerTab.MAIN
            },
            text = {
              Text(
                stringResource(R.string.main_models_tab_title, mainCount),
                color =
                  if (selectedTab == ModelManagerTab.MAIN) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurfaceVariant,
              )
            },
          )
          Tab(
            selected = selectedTab == ModelManagerTab.SUPPLEMENTARY,
            onClick = {
              if (selectedTab != ModelManagerTab.SUPPLEMENTARY) {
                Log.d(
                  TAG,
                  "Analytics: button_clicked, event_type=model_manager_tab_supplementary",
                )
                logButtonClick("model_manager_tab_supplementary")
              }
              selectedTab = ModelManagerTab.SUPPLEMENTARY
            },
            text = {
              Text(
                stringResource(R.string.supplementary_models_tab_title, suppCount),
                color =
                  if (selectedTab == ModelManagerTab.SUPPLEMENTARY) {
                    MaterialTheme.colorScheme.primary
                  } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                  },
              )
            },
          )
        }

        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
          contentPadding =
            PaddingValues(top = 16.dp, bottom = innerPadding.calculateBottomPadding() + 80.dp),
        ) {
          val showSupplementaryTab = selectedTab == ModelManagerTab.SUPPLEMENTARY
          if (showSupplementaryTab && supplementaryUiState != null) {
            supplementaryModelItems(
              uiState = supplementaryUiState,
              modelItemExpandedStates = modelItemExpandedStates,
              viewModel = viewModel,
              tosViewModel = tosViewModel,
              actions = supplementaryActions,
            )
          }
          if (!showSupplementaryTab) {
            items(mainListItems, key = { it.key }) { item ->
              when (item) {
                is MainModelListItem.BuiltInModel -> {
                  val expanded = modelItemExpandedStates.getOrDefault(item.model.name, true)
                  ModelItem(
                    model = item.model,
                    modelVariants = modelVariants.getOrDefault(item.model.name, listOf()),
                    task = null,
                    modelManagerViewModel = viewModel,
                    onModelClicked = handleClickModel,
                    onBenchmarkClicked = onBenchmarkClicked,
                    expanded = expanded,
                    isBenchmarkSupported = item.model.supportModelBenchmark,
                    showBenchmarkActionButton = true,
                    canShowTryIt = canShowTryItInGlobalModelManager(item.model),
                    onExpanded = { modelItemExpandedStates[item.model.name] = it },
                    tosViewModel = tosViewModel,
                    highlightedModelName = highlightedModelName,
                  )
                }
                MainModelListItem.ImportedModelsHeader -> {
                  Text(
                    stringResource(R.string.model_list_imported_models_title),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    modifier =
                      Modifier.semantics { heading() }
                        .padding(horizontal = 16.dp)
                        .padding(top = 32.dp, bottom = 8.dp),
                  )
                }
                is MainModelListItem.ImportedModel -> {
                  ModelItem(
                    model = item.model,
                    task = null,
                    modelManagerViewModel = viewModel,
                    onModelClicked = handleClickModel,
                    onBenchmarkClicked = onBenchmarkClicked,
                    expanded = true,
                    isBenchmarkSupported = item.model.supportModelBenchmark,
                    showBenchmarkActionButton = true,
                    tosViewModel = tosViewModel,
                    highlightedModelName = highlightedModelName,
                  )
                }
              }
            }
          }
        }
      }

      SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(alignment = Alignment.BottomCenter).padding(bottom = 32.dp),
      )

      // Gradient overlay at the bottom.
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .height(innerPadding.calculateBottomPadding())
            .background(
              Brush.verticalGradient(
                colors = listOf(Color.Transparent, MaterialTheme.colorScheme.surfaceContainer)
              )
            )
            .align(Alignment.BottomCenter)
      )
    }
  }

  if (showTaskSelectorBottomSheet) {
    ModalBottomSheet(
      onDismissRequest = { showTaskSelectorBottomSheet = false },
      sheetState = sheetState,
    ) {
      Column(
        modifier = Modifier.padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          stringResource(R.string.model_manager_select_task_title),
          color = MaterialTheme.colorScheme.onSurface,
          style = MaterialTheme.typography.titleLarge,
          modifier = Modifier.padding(bottom = 8.dp).padding(start = 16.dp),
        )
        for (task in taskCandidates) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier =
              Modifier.fillMaxWidth()
                .clickable {
                  val model = modelForTaskCandidate
                  if (model != null) {
                    onModelSelected(task, model)
                  }
                  scope.launch {
                    sheetState.hide()
                    showTaskSelectorBottomSheet = false
                  }
                }
                .padding(horizontal = 16.dp, vertical = 4.dp),
          ) {
            Text(
              if (task.id == BuiltInTaskId.LLM_TEST) {
                stringResource(R.string.test_chat)
              } else {
                task.label
              },
              color = MaterialTheme.colorScheme.onSurface,
              style = MaterialTheme.typography.titleMedium,
            )
            TaskIcon(task = task, width = 40.dp)
          }
        }
      }
    }
  }

  // Import model bottom sheet.
  if (showImportModelSheet) {
    ModalBottomSheet(onDismissRequest = { showImportModelSheet = false }, sheetState = sheetState) {
      Text(
        "Import model",
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(vertical = 4.dp, horizontal = 16.dp),
      )
      Text(
        stringResource(R.string.import_model_terms_subtitle),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
      )
      val cbImportFromLocalFile = stringResource(R.string.cd_import_model_from_local_file_button)
      Box(
        modifier =
          Modifier.clickable {
              scope.launch {
                // Give it sometime to show the click effect.
                delay(200)
                showImportModelSheet = false

                // Show file picker.
                val intent =
                  Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    // Single select.
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                  }
                filePickerLauncher.launch(intent)
              }
            }
            .semantics {
              role = Role.Button
              contentDescription = cbImportFromLocalFile
            }
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
          Icon(Icons.AutoMirrored.Outlined.NoteAdd, contentDescription = null)
          Text("From local model file", modifier = Modifier.clearAndSetSemantics {})
        }
      }
      val cdImportFromHuggingFace = stringResource(R.string.cd_import_model_from_hugging_face)
      Box(
        modifier =
          Modifier.clickable {
              scope.launch {
                delay(200)
                showImportModelSheet = false
                showHuggingFaceUrlDialog = true
              }
            }
            .semantics {
              role = Role.Button
              contentDescription = cdImportFromHuggingFace
            }
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
          Icon(Icons.AutoMirrored.Outlined.NoteAdd, contentDescription = null)
          Text(
            stringResource(R.string.import_model_from_hugging_face),
            modifier = Modifier.clearAndSetSemantics {},
          )
        }
      }
    }
  }

  if (showHfExploreScreen) {
    HfExploreScreen(
      onNavigateUp = { showHfExploreScreen = false },
      onOpenUrlImportDialog = { showHuggingFaceUrlDialog = true },
      onModelCardSelected = { detailedModel ->
        modelDetailsContext =
          ModelDetailsContext(
            model = detailedModel,
            origin =
              ImportOrigin(
                source = OssModelImportLogger.Source.HF_MODEL_CARD,
                modelId = detailedModel.id,
              ),
          )
      },
    )
  }

  // Import dialog
  if (showImportDialog) {
    pendingModelImport?.let { pending ->
      ModelImportDialog(
        uri = pending.uri,
        huggingFaceApiClient = viewModel.huggingFaceApiClient,
        onDismiss = { showImportDialog = false },
        onDone = { info ->
          pendingModelImport = pending.copy(info = info)
          showImportDialog = false
          showHfExploreScreen = false
          showImportingDialog = true
        },
        accessTokenProvider = viewModel::readAccessToken,
        prepareModelImport = viewModel::prepareModelImport,
      )
    }
  }

  // Importing in progress dialog.
  if (showImportingDialog) {
    pendingModelImport?.let { pending ->
      pending.info?.let { info ->
        ModelImportingDialog(
          uri = pending.uri,
          info = info,
          onDismiss = { showImportingDialog = false },
          onError = { viewModel.onModelImportFailed(pending.origin) },
          onDone = {
            viewModel.addImportedLlmModel(info = it, origin = pending.origin)
            showImportingDialog = false
            requestFocus(modelName = it.fileName)

            // Show a snack bar for successful import.
            scope.launch { snackbarHostState.showSnackbar("Model imported successfully") }
          },
        )
      }
    }
  }

  // Alert dialog for unsupported model.
  if (showUnsupportedModelDialog) {
    AlertDialog(
      icon = {
        Icon(
          Icons.Rounded.Error,
          contentDescription = stringResource(R.string.cd_error),
          tint = MaterialTheme.colorScheme.error,
        )
      },
      onDismissRequest = { showUnsupportedModelDialog = false },
      title = { Text(stringResource(R.string.unsupported_model_title)) },
      text = { Text(unsupportedModelErrorMessage) },
      confirmButton = {
        Button(onClick = { showUnsupportedModelDialog = false }) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }

  if (showHuggingFaceUrlDialog) {
    HuggingFaceUrlDialog(
      urlInput = huggingFaceUrlInput,
      onUrlInputChange = { huggingFaceUrlInput = it },
      onDismiss = { showHuggingFaceUrlDialog = false },
      onConfirm = { handleImportUrl(huggingFaceUrlInput) },
    )
  }

  // Model card details sheet
  modelDetailsContext?.let { details ->
    HfModelDetailsSheet(
      modelItem = details.model,
      onDismiss = { modelDetailsContext = null },
      onImportModelFile = { modelId, fileName ->
        val origin = details.origin
        val requestedTaskSlug = details.requestedTaskSlug
        val query = details.query
        val deepLinkSource = details.deepLinkSource
        modelDetailsContext = null
        val fileUrl = GalleryDeepLink.huggingFaceResolveUrl(modelId = modelId, fileName = fileName)
        handleSelectedModelFileUrl(
          fileUrl = fileUrl,
          origin = origin,
          requestedTaskSlug = requestedTaskSlug,
          query = query,
          deepLinkSource = deepLinkSource,
        )
      },
    )
  }
}

private fun validateAndProcessModelUri(
  uri: Uri,
  context: Context,
  isWebImport: Boolean,
  onUnsupportedModelError: (String) -> Unit,
  onValidModelUri: (Uri) -> Unit,
) {
  val fileName = getFileName(context = context, uri = uri)
  Log.d(TAG, "Validating URI: $uri, fileName: $fileName, isWebImport: $isWebImport")
  val hasValidExtension =
    if (isWebImport) {
      fileName != null && fileName.endsWith(".litertlm")
    } else {
      fileName != null && (fileName.endsWith(".task") || fileName.endsWith(".litertlm"))
    }

  when {
    !hasValidExtension -> {
      onUnsupportedModelError(getErrorMessage(context, R.string.unsupported_file_type_error))
    }
    fileName != null && "-web" in fileName.lowercase() -> {
      onUnsupportedModelError(getErrorMessage(context, R.string.unsupported_web_model_error))
    }
    else -> {
      onValidModelUri(uri)
    }
  }
}

private fun getErrorMessage(context: Context, resId: Int, vararg formatArgs: Any): String {
  return context.getString(resId, *formatArgs)
}

// Helper function to get the file name from a URI
private fun getFileName(context: Context, uri: Uri): String? {
  when {
    uri.scheme == "content" -> {
      context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (nameIndex != -1) {
            return cursor.getString(nameIndex)
          }
        }
      }
    }
    uri.scheme == "file" || isHttpOrHttps(uri) -> {
      return uri.lastPathSegment
    }
  }
  return null
}

internal fun countSpeechSupplementaryModels(models: List<Model>): Int = models.count {
  it.modelType != ModelType.TRACKING
}

internal fun canShowTryItInGlobalModelManager(model: Model): Boolean =
  model.modelType != ModelType.TRACKING
