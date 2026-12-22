package com.kaorios.patcher.ui.screen.browser

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.res.stringResource
import com.kaorios.patcher.R
import com.kaorios.patcher.data.log.LogPasteUploader
import com.kaorios.patcher.data.settings.EditorPrefs
import com.kaorios.patcher.domain.actions.AutoPatchPlan
import com.kaorios.patcher.domain.model.WorkMode
import com.kaorios.patcher.domain.usecase.BuildUseCase
import com.kaorios.patcher.ui.component.AndroidVersionSelector
import kotlinx.coroutines.launch
import java.io.File

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FileBrowserScreen(
    workDir: String,
    onBack: () -> Unit,
    onOpenFile: (String) -> Unit,
    onOpenLog: () -> Unit,
    vm: FileBrowserViewModel = viewModel()
) {
    val ctx = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(workDir) { vm.load(workDir) }

    var actionMenuExpanded by remember { mutableStateOf(false) }
    var showBuildDialog by remember { mutableStateOf(false) }
    var showDexMarkDialog by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showImportRootPicker by remember { mutableStateOf(false) }
    var showAutoPatchDialog by remember { mutableStateOf(false) }
    var selectedAndroidVersion by remember {
        mutableIntStateOf(AutoPatchPlan.sdkIntToAndroidVersion(Build.VERSION.SDK_INT))
    }
    var searchExpanded by remember { mutableStateOf(false) }
    var pendingQuery by remember { mutableStateOf("") }
    var importTargetRoot by remember { mutableStateOf<File?>(null) }
    var uploadingLog by remember { mutableStateOf(false) }
    val editorPrefs by EditorPrefs.flow(ctx).collectAsState(initial = EditorPrefs.Snapshot())

    var pendingBuildKind by remember { mutableStateOf<BuildUseCase.BuildKind?>(null) }
    var pendingIncludeToolboxApk by remember { mutableStateOf(false) }

    val actionState by vm.actionState.collectAsStateWithLifecycle()
    LaunchedEffect(actionState.results, actionState.error, actionState.running) {
        if (actionState.running) return@LaunchedEffect
        val err = actionState.error
        if (err != null) {
            snackbar.showSnackbar(ctx.getString(R.string.actions_error_fmt, err))
            vm.consumeActionResults()
        } else if (actionState.results.isNotEmpty()) {
            val okCount = actionState.results.count { it.ok }
            val ver = actionState.androidVersion ?: AutoPatchPlan.sdkIntToAndroidVersion(Build.VERSION.SDK_INT)
            snackbar.showSnackbar(
                ctx.getString(
                    R.string.auto_patch_done_fmt,
                    ver,
                    okCount,
                    actionState.results.size
                )
            )
            vm.consumeActionResults()
        }
    }

    BackHandler(enabled = true) {
        when {
            state.selectionMode -> vm.clearSelection()
            searchExpanded -> {
                searchExpanded = false
                pendingQuery = ""
                vm.clearQuery()
            }
            else -> showExitConfirm = true
        }
    }

    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val kind = pendingBuildKind ?: BuildUseCase.BuildKind.JAR
        val includeApk = pendingIncludeToolboxApk
        pendingBuildKind = null
        pendingIncludeToolboxApk = false
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            vm.build(uri, kind, includeApk)
        }
        // Cancel folder picker → không làm gì, ở lại màn hình hiện tại
    }

    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val root = importTargetRoot
        if (uri != null && root != null) {
            vm.importDex(root, uri) { ok, msg ->
                scope.launch { snackbar.showSnackbar(msg) }
            }
        }
        importTargetRoot = null
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            vm.exportSelectedAsDex(uri) { _, msg -> scope.launch { snackbar.showSnackbar(msg) } }
        }
    }

    LaunchedEffect(state.buildDone, state.buildError) {
        state.buildDone?.let { snackbar.showSnackbar(it); vm.consumeBuildNotice() }
        state.buildError?.let {
            snackbar.showSnackbar(ctx.getString(R.string.build_fail_fmt, it))
            vm.consumeBuildNotice()
        }
    }
    LaunchedEffect(state.toast) {
        state.toast?.let { snackbar.showSnackbar(it); vm.consumeToast() }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (state.selectionMode) {
                            stringResource(R.string.browser_title_selection_fmt, state.selectedKeys.size)
                        } else {
                            stringResource(R.string.browser_title_workspace)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (state.selectionMode) vm.clearSelection()
                        else showExitConfirm = true
                    }) {
                        Icon(
                            if (state.selectionMode) Icons.Filled.Close
                            else Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null
                        )
                    }
                },
                actions = {
                    IconButton(
                        enabled = !uploadingLog,
                        onClick = {
                            if (uploadingLog) return@IconButton
                            uploadingLog = true
                            scope.launch {
                                val msg = LogPasteUploader.shareCurrentLogMessage(ctx, editorPrefs.logPasteProvider)
                                uploadingLog = false
                                snackbar.showSnackbar(msg)
                            }
                        }
                    ) {
                        if (uploadingLog) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.cd_save_log))
                        }
                    }
                    IconButton(onClick = { showBuildDialog = true }) {
                        Icon(Icons.Filled.Build, contentDescription = stringResource(R.string.cd_build))
                    }
                    Box {
                        IconButton(onClick = { actionMenuExpanded = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_actions))
                        }
                        DropdownMenu(
                            expanded = actionMenuExpanded,
                            onDismissRequest = { actionMenuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(stringResource(R.string.browser_menu_toggle_virtual), modifier = Modifier.weight(1f))
                                        Switch(
                                            checked = state.virtualMerge,
                                            onCheckedChange = {
                                                actionMenuExpanded = false
                                                vm.toggleVirtualMerge()
                                            }
                                        )
                                    }
                                },
                                onClick = {
                                    actionMenuExpanded = false
                                    vm.toggleVirtualMerge()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_menu_log)) },
                                onClick = { actionMenuExpanded = false; onOpenLog() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_menu_mark_dex)) },
                                onClick = {
                                    actionMenuExpanded = false
                                    showDexMarkDialog = true
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
        ) {
            BrowserToolbar(
                searchExpanded = searchExpanded,
                onToggleSearch = {
                    searchExpanded = !searchExpanded
                    if (!searchExpanded) {
                        pendingQuery = ""; vm.clearQuery(); keyboard?.hide()
                    }
                },
                selectionCount = state.selectedKeys.size,
                onImport = {
                    val roots = state.roots.map { it.rootDecompDir }
                    when {
                        roots.isEmpty() -> {
                            scope.launch {
                                snackbar.showSnackbar(ctx.getString(R.string.browser_no_workspace_snackbar))
                            }
                        }
                        roots.size == 1 -> {
                            importTargetRoot = roots[0]
                            importPicker.launch(arrayOf("*/*"))
                        }
                        else -> showImportRootPicker = true
                    }
                },
                onDelete = { showDeleteConfirm = true },
                onExport = {
                    exportPicker.launch("merged_${System.currentTimeMillis()}.dex")
                },
                onActions = { showAutoPatchDialog = true },
                showActions = state.mode == WorkMode.KAORIOS_PATCHER,
                actionsRunning = actionState.running
            )

            AnimatedVisibility(searchExpanded) {
                OutlinedTextField(
                    value = pendingQuery,
                    onValueChange = { pendingQuery = it },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (pendingQuery.isNotEmpty()) {
                            IconButton(onClick = {
                                pendingQuery = ""; vm.clearQuery(); keyboard?.hide()
                            }) { Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cd_clear)) }
                        }
                    },
                    placeholder = { Text(stringResource(R.string.browser_search_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        vm.submitQuery(pendingQuery.trim()); keyboard?.hide()
                    }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            if (state.query.isNotBlank()) {
                Text(
                    stringResource(
                        R.string.browser_search_count_fmt,
                        state.query,
                        state.visibleNodes.size
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                )
            }

            AnimatedVisibility(state.building || state.searching || state.loading) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        when {
                            state.loading -> stringResource(R.string.browser_loading)
                            state.searching -> stringResource(R.string.browser_searching_fmt, state.query)
                            else -> state.buildStage
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }

            HorizontalDivider()

            when {
                state.visibleNodes.isEmpty() && !state.loading -> EmptyBrowser(state)
                state.mode == WorkMode.KAORIOS_PATCHER && state.query.isBlank() ->
                    SplitTree(state, vm, onOpenFile)
                else -> SingleTree(state, vm, onOpenFile)
            }
        }
    }

    if (showExitConfirm) {
        AlertDialog(
            onDismissRequest = { showExitConfirm = false },
            title = { Text(stringResource(R.string.browser_exit_confirm_title)) },
            text = { Text(stringResource(R.string.browser_exit_confirm_body)) },
            confirmButton = {
                TextButton(onClick = { showExitConfirm = false; onBack() }) {
                    Text(stringResource(R.string.action_exit))
                }
            },
            dismissButton = {
                TextButton(onClick = { showExitConfirm = false }) {
                    Text(stringResource(R.string.action_stay))
                }
            }
        )
    }

    if (showBuildDialog) {
        if (state.mode == WorkMode.KAORIOS_PATCHER) {
            AlertDialog(
                onDismissRequest = { showBuildDialog = false },
                title = { Text(stringResource(R.string.browser_build_dialog_kaorios_title)) },
                text = {
                    Column {
                        Text(
                            stringResource(R.string.browser_build_desc_jar),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            stringResource(R.string.browser_build_desc_module),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.size(12.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val next = !editorPrefs.includeToolboxApk
                                    scope.launch {
                                        EditorPrefs.update(ctx) { copy(includeToolboxApk = next) }
                                    }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Checkbox(
                                checked = editorPrefs.includeToolboxApk,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        EditorPrefs.update(ctx) { copy(includeToolboxApk = checked) }
                                    }
                                }
                            )
                            Column(Modifier.weight(1f).padding(start = 4.dp, top = 8.dp)) {
                                Text(
                                    stringResource(R.string.browser_build_include_toolbox_apk),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    stringResource(R.string.browser_build_include_toolbox_apk_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        showBuildDialog = false
                        pendingBuildKind = BuildUseCase.BuildKind.MODULE
                        pendingIncludeToolboxApk = editorPrefs.includeToolboxApk
                        treePicker.launch(null)
                    }) { Text(stringResource(R.string.browser_build_module_button)) }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            showBuildDialog = false
                            pendingBuildKind = BuildUseCase.BuildKind.JAR
                            pendingIncludeToolboxApk = false
                            treePicker.launch(null)
                        }) { Text(stringResource(R.string.browser_build_jar_button)) }
                        TextButton(onClick = { showBuildDialog = false }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = { showBuildDialog = false },
                title = { Text(stringResource(R.string.browser_build_dialog_title_jar)) },
                text = {
                    Text(stringResource(R.string.browser_build_desc_default))
                },
                confirmButton = {
                    TextButton(onClick = {
                        showBuildDialog = false
                        pendingBuildKind = BuildUseCase.BuildKind.JAR
                        treePicker.launch(null)
                    }) { Text(stringResource(R.string.action_continue)) }
                },
                dismissButton = {
                    TextButton(onClick = { showBuildDialog = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }

    if (showDexMarkDialog) {
        DexMarkDialog(state = state, vm = vm, onDismiss = { showDexMarkDialog = false })
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = {
                Text(stringResource(R.string.browser_delete_confirm_title_fmt, state.selectedKeys.size))
            },
            text = { Text(stringResource(R.string.browser_delete_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    vm.deleteSelected { }
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showAutoPatchDialog) {
        AutoPatchDialog(
            selectedVersion = selectedAndroidVersion,
            detectedVersion = AutoPatchPlan.sdkIntToAndroidVersion(Build.VERSION.SDK_INT),
            detectedSdkInt = Build.VERSION.SDK_INT,
            onSelectVersion = { selectedAndroidVersion = it },
            onDismiss = { showAutoPatchDialog = false },
            onConfirm = {
                showAutoPatchDialog = false
                vm.runAutoPatch(selectedAndroidVersion)
            }
        )
    }

    if (actionState.running) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.auto_patch_progress_title)) },
            text = {
                Column {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.size(8.dp))
                    Text(actionState.stage, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {}
        )
    }

    if (showImportRootPicker) {
        AlertDialog(
            onDismissRequest = { showImportRootPicker = false },
            title = { Text(stringResource(R.string.browser_import_picker_title)) },
            text = {
                Column {
                    state.roots.forEach { root ->
                        val cleanName = root.displayName
                            .removeSuffix("_dex_decomp")
                            .replaceFirstChar { it.titlecase() }
                        TextButton(
                            onClick = {
                                showImportRootPicker = false
                                importTargetRoot = root.rootDecompDir
                                importPicker.launch(arrayOf("*/*"))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(cleanName, modifier = Modifier.weight(1f))
                            Icon(Icons.Filled.ChevronRight, contentDescription = null)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImportRootPicker = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun BrowserToolbar(
    searchExpanded: Boolean,
    onToggleSearch: () -> Unit,
    selectionCount: Int,
    onImport: () -> Unit,
    onDelete: () -> Unit,
    onExport: () -> Unit,
    onActions: () -> Unit,
    showActions: Boolean,
    actionsRunning: Boolean
) {
    val hasSelection = selectionCount > 0
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onToggleSearch) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = stringResource(R.string.cd_search),
                    tint = if (searchExpanded) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface
                )
            }
            IconButton(onClick = onImport) {
                Icon(Icons.Filled.FileDownload, contentDescription = stringResource(R.string.cd_import_dex))
            }
            IconButton(onClick = onDelete, enabled = hasSelection) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.cd_delete_selection),
                    tint = if (hasSelection) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.outline
                )
            }
            IconButton(onClick = onExport, enabled = hasSelection) {
                Icon(
                    Icons.Filled.FileUpload,
                    contentDescription = stringResource(R.string.cd_export_merged_dex),
                    tint = if (hasSelection) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.outline
                )
            }
            if (showActions) {
                IconButton(onClick = onActions, enabled = !actionsRunning) {
                    Icon(
                        Icons.Filled.AutoFixHigh,
                        contentDescription = stringResource(R.string.cd_actions),
                        tint = if (actionsRunning) MaterialTheme.colorScheme.outline
                        else MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (hasSelection) {
                Text(
                    "$selectionCount",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 10.dp)
                )
            }
        }
    }
    HorizontalDivider()
}

@Composable
private fun EmptyBrowser(state: FileBrowserViewModel.UiState) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            if (state.query.isNotBlank()) {
                stringResource(R.string.browser_empty_search_fmt, state.query)
            } else {
                stringResource(R.string.browser_empty)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (state.query.isBlank() && state.workDir != null) {
            Spacer(Modifier.size(6.dp))
            Text(
                state.workDir.absolutePath,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}

@Composable
private fun SingleTree(
    state: FileBrowserViewModel.UiState,
    vm: FileBrowserViewModel,
    onOpenFile: (String) -> Unit
) {
    val hScroll = rememberScrollState()
    LazyColumn(
        Modifier
            .fillMaxSize()
            .horizontalScroll(hScroll)
    ) {
        items(state.visibleNodes, key = { it.expandKey() }) { node ->
            NodeRow(
                node = node,
                onClick = { handleClick(state, vm, node, onOpenFile) },
                onLongClick = { vm.beginSelection(node) },
                expanded = node.expandKey() in state.expanded,
                selected = node.expandKey() in state.selectedKeys
            )
        }
    }
}

@Composable
private fun SplitTree(
    state: FileBrowserViewModel.UiState,
    vm: FileBrowserViewModel,
    onOpenFile: (String) -> Unit
) {
    val left = state.roots.firstOrNull { it.displayName.startsWith("framework") }
    val right = state.roots.firstOrNull { it.displayName.startsWith("services") }
    val r1 = left ?: state.roots.getOrNull(0)
    val r2 = right ?: state.roots.getOrNull(1)

    Row(Modifier.fillMaxSize()) {
        SplitColumn(
            title = r1?.displayName?.removeSuffix("_dex_decomp")
                ?.replaceFirstChar { it.titlecase() }
                ?: stringResource(R.string.browser_split_pane_left),
            root = r1, state = state, vm = vm, onOpenFile = onOpenFile,
            modifier = Modifier.weight(1f).fillMaxHeight()
        )
        VerticalDivider(Modifier.fillMaxHeight())
        SplitColumn(
            title = r2?.displayName?.removeSuffix("_dex_decomp")
                ?.replaceFirstChar { it.titlecase() }
                ?: stringResource(R.string.browser_split_pane_right),
            root = r2, state = state, vm = vm, onOpenFile = onOpenFile,
            modifier = Modifier.weight(1f).fillMaxHeight()
        )
    }
}

@Composable
private fun SplitColumn(
    title: String,
    root: FileBrowserViewModel.Node?,
    state: FileBrowserViewModel.UiState,
    vm: FileBrowserViewModel,
    onOpenFile: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val rootPath = root?.rootDecompDir?.absolutePath
    val nodesForPane = remember(state.visibleNodes, rootPath) {
        if (rootPath == null) emptyList()
        else state.visibleNodes.filter { it.rootDecompDir.absolutePath == rootPath }
    }
    Column(modifier) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        HorizontalDivider()
        if (nodesForPane.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.browser_pane_empty),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val hScroll = rememberScrollState()
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .horizontalScroll(hScroll)
            ) {
                items(nodesForPane, key = { it.expandKey() }) { node ->
                    NodeRow(
                        node = node,
                        onClick = { handleClick(state, vm, node, onOpenFile) },
                        onLongClick = { vm.beginSelection(node) },
                        expanded = node.expandKey() in state.expanded,
                        selected = node.expandKey() in state.selectedKeys
                    )
                }
            }
        }
    }
}

private fun handleClick(
    state: FileBrowserViewModel.UiState,
    vm: FileBrowserViewModel,
    node: FileBrowserViewModel.Node,
    onOpenFile: (String) -> Unit
) {
    if (state.selectionMode) {
        vm.toggleSelect(node)
    } else if (node.isDir) {
        vm.toggleExpand(node)
    } else {
        onOpenFile(node.primaryFile.absolutePath)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeRow(
    node: FileBrowserViewModel.Node,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    expanded: Boolean,
    selected: Boolean
) {
    val rotation by animateFloatAsState(if (expanded) 90f else 0f, label = "chevron")
    val indent = (node.depth * 12).dp
    val bgColor =
        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        else androidx.compose.ui.graphics.Color.Transparent

    Row(
        modifier = Modifier
            .height(22.dp)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(bgColor)
            .padding(horizontal = 4.dp, vertical = 0.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Spacer(Modifier.size(indent))

        if (node.isDir) {
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(rotation)
            )
            Spacer(Modifier.size(2.dp))
            Icon(
                if (expanded) Icons.Filled.FolderOpen else Icons.Filled.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp)
            )
        } else {
            Spacer(Modifier.size(16.dp))
            val isSmali = node.displayName.endsWith(".smali", ignoreCase = true)
            Icon(
                if (isSmali) Icons.Filled.Code else Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
                tint = if (isSmali) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
        }
        Spacer(Modifier.size(5.dp))
        Text(
            node.displayName,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = TextUnit(12.5f, TextUnitType.Sp),
                lineHeight = TextUnit(14f, TextUnitType.Sp)
            ),
            fontWeight = if (node.depth == 0 || selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DexMarkDialog(
    state: FileBrowserViewModel.UiState,
    vm: FileBrowserViewModel,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.browser_dex_mark_title)) },
        text = {
            Column(Modifier.heightIn(min = 200.dp, max = 480.dp)) {
                Text(
                    stringResource(R.string.browser_dex_mark_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.size(8.dp))
                LazyColumn(Modifier.fillMaxSize()) {
                    state.roots.forEach { root ->
                        item {
                            Text(
                                root.displayName,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                        items(
                            vm.dexInfoFor(root.rootDecompDir),
                            key = { "${root.expandKey()}|${it.name}" }
                        ) { info ->
                            val value = info.entry.value
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {
                                            vm.setEditedValue(
                                                root.rootDecompDir, info.name,
                                                if (value == 1) 0 else 1
                                            )
                                        },
                                        onLongClick = {}
                                    )
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = value == 1,
                                    onCheckedChange = { checked ->
                                        vm.setEditedValue(
                                            root.rootDecompDir, info.name,
                                            if (checked) 1 else 0
                                        )
                                    }
                                )
                                Spacer(Modifier.size(4.dp))
                                Text(info.name, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    stringResource(R.string.browser_dex_version_fmt, info.entry.version),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
        }
    )
}

@Composable
private fun AutoPatchDialog(
    selectedVersion: Int,
    detectedVersion: Int,
    detectedSdkInt: Int,
    onSelectVersion: (Int) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.auto_patch_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.auto_patch_dialog_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AndroidVersionSelector(
                    selectedVersion = selectedVersion,
                    detectedVersion = detectedVersion,
                    detectedSdkInt = detectedSdkInt,
                    onSelect = onSelectVersion
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.auto_patch_dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
