package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Play
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderOpen
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.skills.SkillNameProblem
import me.rerere.rikkahub.skills.SkillRenameResult
import me.rerere.rikkahub.skills.SkillTestRunner
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.layout.imePadding

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun SkillDetailPage(skillName: String) {
    val vm = koinViewModel<SkillDetailVM>()
    val skillsVm = koinViewModel<SkillsVM>()
    LaunchedEffect(skillName) { vm.init(skillName) }

    val tree by vm.tree.collectAsStateWithLifecycle()
    val isReadOnly by vm.readOnly.collectAsStateWithLifecycle()
    val origin by vm.origin.collectAsStateWithLifecycle()
    val localModified by vm.localModified.collectAsStateWithLifecycle()
    val hasBackup by vm.hasBackup.collectAsStateWithLifecycle()
    val declaredTools by vm.declaredTools.collectAsStateWithLifecycle()
    val enabledToolNames by vm.enabledToolNames.collectAsStateWithLifecycle()
    val checkingUpdate by vm.checkingUpdate.collectAsStateWithLifecycle()
    val updateCheck by vm.updateCheck.collectAsStateWithLifecycle()
    val derivedSourceHasUpdate by vm.derivedSourceHasUpdate.collectAsStateWithLifecycle()
    val derivedSourceMissing by vm.derivedSourceMissing.collectAsStateWithLifecycle()
    val secretNames by vm.secretNames.collectAsStateWithLifecycle()
    val ambiguousSecretCount by vm.ambiguousSecretCount.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val toaster = LocalToaster.current

    var editingFile by remember { mutableStateOf<SkillFile?>(null) }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SkillFile?>(null) }
    var showTester by rememberSaveable { mutableStateOf(false) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var showDuplicateDialog by rememberSaveable { mutableStateOf(false) }
    var duplicateError by rememberSaveable { mutableStateOf<String?>(null) }
    var duplicateInProgress by rememberSaveable { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val isBundled = skillsVm.isBundledSkillName(skillName) && !isReadOnly
    val skillMdFile = remember(tree) {
        fun find(nodes: List<SkillFileNode>): SkillFile? {
            for (node in nodes) {
                when (node) {
                    is SkillFileNode.FileNode ->
                        if (node.skillFile.relativePath == "SKILL.md") return node.skillFile
                    is SkillFileNode.DirNode -> find(node.children)?.let { return it }
                }
            }
            return null
        }
        find(tree)
    }
    val deleteFailedMsg = stringResource(R.string.skill_detail_page_delete_failed)
    val restoredMsg = stringResource(R.string.skill_store_restored)
    val restoreFailedTemplate = stringResource(R.string.skill_restore_failed)
    val updateAppliedMsg = stringResource(R.string.skill_update_applied)
    val updateFailedMsg = stringResource(R.string.skill_update_failed, "")
    val rollbackDoneMsg = stringResource(R.string.skill_update_rollback_done)
    val rollbackFailedMsg = stringResource(R.string.skill_update_rollback_failed)
    val bindDoneMsg = stringResource(R.string.skill_origin_bind_done)
    val bindFailedMsg = stringResource(R.string.skill_origin_bind_failed)
    val unbindDoneMsg = stringResource(R.string.skill_origin_unbind_done)
    val unbindFailedMsg = stringResource(R.string.skill_origin_unbind_failed)
    val nameConflictMsg = stringResource(R.string.skill_detail_name_conflict)
    val nameInvalidMsg = stringResource(R.string.skill_detail_name_invalid)
    val nameSameMsg = stringResource(R.string.skill_detail_name_same)
    val renameFailedMsg = stringResource(R.string.skill_detail_rename_failed)
    val renameRecoveryMsg = stringResource(R.string.skill_detail_rename_recovery_required)
    val duplicateFailedMsg = stringResource(R.string.skill_detail_duplicate_failed)
    // 成功提示带新名：先取模板，回调里再 format（Composable 内不取资源值）
    val renameSuccessTemplate = stringResource(R.string.skill_detail_rename_success, "%s")
    val duplicateSuccessTemplate = stringResource(R.string.skill_detail_duplicate_success, "%s")
    fun nameProblemMessage(problem: SkillNameProblem): String = when (problem) {
        SkillNameProblem.CONFLICT -> nameConflictMsg
        SkillNameProblem.SAME_AS_CURRENT -> nameSameMsg
        SkillNameProblem.BLANK, SkillNameProblem.INVALID -> nameInvalidMsg
    }
    val exportSuccessMsg = stringResource(R.string.skill_detail_export_success)
    val exportFailedMsg = stringResource(R.string.skill_detail_export_failed)
    val exportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts
            .CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            val out = runCatching { context.contentResolver.openOutputStream(uri) }
                .getOrNull()
            if (out == null) {
                toaster.show(exportFailedMsg)
            } else {
                vm.exportSkill(out) { result ->
                    toaster.show(
                        when {
                            result == null -> exportFailedMsg
                            result.excludedHiddenCount > 0 -> resources.getString(
                                R.string.skill_export_hidden_excluded_format,
                                result.excludedHiddenCount,
                            )
                            else -> exportSuccessMsg
                        },
                    )
                }
            }
        }
    }

    val scrollState = rememberScrollState()
    var previousScrollOffset by remember { mutableIntStateOf(0) }
    val fabVisible by remember {
        derivedStateOf {
            val delta = scrollState.value - previousScrollOffset
            previousScrollOffset = scrollState.value
            delta <= 0
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(skillName) },
                navigationIcon = { BackButton() },
                actions = {
                    if (isBundled) {
                        IconButton(onClick = { showRestoreConfirm = true }) {
                            Icon(
                                imageVector = HugeIcons.Refresh01,
                                contentDescription = stringResource(R.string.skill_store_restore_bundled),
                            )
                        }
                    }
                    if (isReadOnly) {
                        Text(
                            stringResource(R.string.skill_builtin_read_only),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    if (!isReadOnly && skillMdFile != null) {
                        IconButton(onClick = { editingFile = skillMdFile }) {
                            Icon(
                                imageVector = HugeIcons.PencilEdit01,
                                contentDescription = stringResource(R.string.skill_detail_edit_skill_md),
                            )
                        }
                    }
                    IconButton(onClick = { showTester = true }) {
                        Icon(
                            imageVector = HugeIcons.Play,
                            contentDescription = stringResource(R.string.skill_tester_title),
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = fabVisible && !isReadOnly,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
            ) {
                FloatingActionButton(onClick = { showAddDialog = true }) {
                    Icon(HugeIcons.Add01, contentDescription = null)
                }
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(innerPadding + PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!isReadOnly && skillMdFile != null) {
                FilledTonalButton(
                    onClick = { editingFile = skillMdFile },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.PencilEdit01,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.skill_detail_edit_skill_md),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isReadOnly) {
                    FilledTonalButton(
                        onClick = { showRenameDialog = true },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.PencilEdit01,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.skill_detail_rename),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                FilledTonalButton(
                    onClick = {
                        duplicateError = null
                        duplicateInProgress = false
                        showDuplicateDialog = true
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.skill_detail_duplicate),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                FilledTonalButton(
                    onClick = { exportLauncher.launch("$skillName.zip") },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Share01,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.skill_detail_export),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            SkillOriginSection(
                skillName = skillName,
                origin = origin,
                localModified = localModified,
                hasBackup = hasBackup,
                declaredTools = declaredTools,
                enabledToolNames = enabledToolNames,
                checkingUpdate = checkingUpdate,
                updateCheck = updateCheck,
                onCheckUpdate = { vm.checkUpdate() },
                onDismissUpdateCheck = { vm.dismissUpdateCheck() },
                onApplyUpdate = {
                    vm.applyUpdate { ok ->
                        toaster.show(if (ok) updateAppliedMsg else updateFailedMsg)
                    }
                },
                onRollback = {
                    vm.rollback { ok ->
                        toaster.show(if (ok) rollbackDoneMsg else rollbackFailedMsg)
                    }
                },
                onBindSource = { url ->
                    vm.bindSource(url) { ok ->
                        toaster.show(if (ok) bindDoneMsg else bindFailedMsg)
                    }
                },
                onUnbindSource = {
                    vm.unbindSource { ok ->
                        toaster.show(if (ok) unbindDoneMsg else unbindFailedMsg)
                    }
                },
                onMarkLocalCreated = { vm.markLocalCreated { } },
                onSetAutoUpdate = { vm.setAutoUpdate(it) },
                derivedSourceHasUpdate = derivedSourceHasUpdate,
                derivedSourceMissing = derivedSourceMissing,
            )
            SkillSecretsSection(
                secretNames = secretNames,
                ambiguousSecretCount = ambiguousSecretCount,
                onSave = { name, value, isNew, onResult ->
                    vm.saveSecret(name, value, isNew, onResult)
                },
                onRemove = { name, onResult -> vm.removeSecret(name, onResult) },
                showMessage = { toaster.show(it) },
            )
            if (tree.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = CustomColors.listItemColors.containerColor,
                ) {
                    Column {
                        FileTree(
                            nodes = tree,
                            depth = 0,
                            onEdit = { editingFile = it },
                            onDelete = { if (!isReadOnly) deleteTarget = it },
                            readOnly = isReadOnly,
                        )
                    }
                }
            }
        }
    }

    editingFile?.let { skillFile ->
        var loadedContent by remember(skillFile.relativePath) { mutableStateOf<String?>(null) }
        val readFailedMsg = stringResource(R.string.chat_input_file_read_failed, skillFile.relativePath)
        LaunchedEffect(skillFile.relativePath) {
            vm.readFile(skillFile)
                .onSuccess { loadedContent = it }
                .onFailure { err ->
                    toaster.show(err.message ?: readFailedMsg)
                    editingFile = null
                }
        }
        loadedContent?.let { initial ->
            EditFileDialog(
                skillFile = skillFile,
                readOnly = isReadOnly,
                remoteWarning = skillFile.relativePath == "SKILL.md" && origin.isRemote,
                initialContent = initial,
                onDismiss = { editingFile = null },
                onConfirm = { content ->
                    vm.saveFile(skillFile.relativePath, content) { error ->
                        if (error == null) {
                            editingFile = null
                        } else {
                            toaster.show(error)
                        }
                    }
                },
            )
        }
    }

    if (showAddDialog) {
        AddFileDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { fileName, content ->
                vm.saveFile(fileName, content) { error ->
                    if (error == null) {
                        showAddDialog = false
                    } else {
                        toaster.show(error)
                    }
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.skill_detail_page_delete_file),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleteTarget?.let { skillFile ->
                vm.deleteFile(skillFile) { success ->
                    if (!success) toaster.show(deleteFailedMsg)
                }
            }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        Text(stringResource(R.string.skill_detail_page_delete_confirm, deleteTarget?.relativePath ?: ""))
    }

    if (showRenameDialog) {
        SkillNameDialog(
            title = stringResource(R.string.skill_detail_rename),
            hint = stringResource(R.string.skill_detail_rename_hint),
            initialName = skillName,
            onDismiss = { showRenameDialog = false },
            onConfirm = { newName ->
                vm.renameSkill(newName) { result, targetName ->
                    when (result) {
                        is SkillRenameResult.Success -> {
                            showRenameDialog = false
                            toaster.show(renameSuccessTemplate.format(targetName))
                            navController.popBackStack()
                            navController.navigate(Screen.SkillDetail(targetName))
                        }
                        is SkillRenameResult.Rejected ->
                            toaster.show(nameProblemMessage(result.problem))
                        SkillRenameResult.Failed -> toaster.show(renameFailedMsg)
                        is SkillRenameResult.RecoveryRequired -> toaster.show(renameRecoveryMsg)
                    }
                }
            },
        )
    }

    if (showDuplicateDialog) {
        SkillNameDialog(
            title = stringResource(R.string.skill_detail_duplicate),
            hint = stringResource(R.string.skill_detail_duplicate_hint),
            initialName = remember { vm.suggestedCopyName() },
            onDismiss = {
                if (!duplicateInProgress) {
                    duplicateError = null
                    showDuplicateDialog = false
                }
            },
            onConfirm = { newName ->
                duplicateError = null
                duplicateInProgress = true
                vm.duplicateSkill(newName) { result, targetName ->
                    duplicateInProgress = false
                    when (result) {
                        is SkillRenameResult.Success -> {
                            duplicateError = null
                            showDuplicateDialog = false
                            toaster.show(duplicateSuccessTemplate.format(targetName))
                            navController.navigate(Screen.SkillDetail(targetName))
                        }
                        is SkillRenameResult.Rejected ->
                            duplicateError = nameProblemMessage(result.problem)
                        SkillRenameResult.Failed -> duplicateError = duplicateFailedMsg
                        is SkillRenameResult.RecoveryRequired -> duplicateError = renameRecoveryMsg
                    }
                }
            },
            error = duplicateError,
            isLoading = duplicateInProgress,
        )
    }

    if (showTester) {
        SkillTesterSheet(
            skillName = skillName,
            onDismiss = { showTester = false },
        )
    }

    RikkaConfirmDialog(
        show = showRestoreConfirm,
        title = stringResource(R.string.skill_store_restore_bundled),
        confirmText = stringResource(R.string.skill_store_restore),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            skillsVm.restoreBundledSkill(skillName) { success ->
                toaster.show(
                    if (success) restoredMsg
                    else restoreFailedTemplate.format(skillName),
                )
            }
            showRestoreConfirm = false
        },
        onDismiss = { showRestoreConfirm = false },
    ) {
        Text(stringResource(R.string.skill_store_restore_bundled_confirm))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillTesterSheet(
    skillName: String,
    onDismiss: () -> Unit,
) {
    val runner = koinInject<SkillTestRunner>()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var prompt by rememberSaveable { mutableStateOf("") }
    val stateFlow = remember { MutableStateFlow<SkillTestRunner.TestRunState>(SkillTestRunner.TestRunState.Idle) }
    val state by stateFlow.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.7f)
                    .imePadding()
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.skill_tester_title, skillName),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.cancel))
                }
            }

            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text(stringResource(R.string.skill_tester_prompt_placeholder)) },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )

            var isEnqueued by remember { mutableStateOf(false) }
            LaunchedEffect(state) {
                if (state is SkillTestRunner.TestRunState.Done ||
                    state is SkillTestRunner.TestRunState.Error ||
                    state is SkillTestRunner.TestRunState.Idle
                ) {
                    isEnqueued = false
                }
            }
            FilledTonalButton(
                onClick = {
                    val current = prompt
                    isEnqueued = true
                    scope.launch {
                        runner.runOnce(skillName, current).collect { stateFlow.value = it }
                    }
                },
                enabled =
                    prompt.isNotBlank() && !isEnqueued &&
                        state !is SkillTestRunner.TestRunState.Running,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.skill_tester_run))
            }

            when (val s = state) {
                is SkillTestRunner.TestRunState.Idle -> Unit

                is SkillTestRunner.TestRunState.Running -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            stringResource(R.string.skill_tester_running),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                is SkillTestRunner.TestRunState.Done -> {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = s.text.ifBlank { stringResource(R.string.skill_tester_done_no_text) },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (s.imageUrls.isNotEmpty()) {
                            Text(
                                text = "[${s.imageUrls.size} image part(s)]",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                is SkillTestRunner.TestRunState.Error -> {
                    val msg =
                        if (s.error == "tester_timeout") {
                            stringResource(R.string.skill_tester_timeout_error)
                        } else {
                            "${s.error}${s.detail?.let { ": $it" }.orEmpty()}"
                        }
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun FileTree(
    nodes: List<SkillFileNode>,
    depth: Int,
    onEdit: (SkillFile) -> Unit,
    onDelete: (SkillFile) -> Unit,
    readOnly: Boolean = false,
) {
    nodes.fastForEach { node ->
        when (node) {
            is SkillFileNode.FileNode -> {
                FileItem(
                    skillFile = node.skillFile,
                    depth = depth,
                    onEdit = { onEdit(node.skillFile) },
                    onDelete = { onDelete(node.skillFile) },
                    readOnly = readOnly,
                )
            }

            is SkillFileNode.DirNode -> {
                DirItem(
                    node = node,
                    depth = depth,
                    onEdit = onEdit,
                    onDelete = onDelete,
                    readOnly = readOnly,
                )
            }
        }
    }
}

private val TreeIndent = 24.dp

@Composable
private fun FileItem(
    skillFile: SkillFile,
    depth: Int,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    readOnly: Boolean,
) {
    val deletable = !readOnly && skillFile.relativePath != "SKILL.md"
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onEdit)
                .heightIn(min = 64.dp)
                .padding(start = 16.dp + TreeIndent * depth, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CardGroupIcon(HugeIcons.File02)
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = skillFile.file.name,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = skillFile.file.length().fileSizeToString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onEdit) {
            Icon(
                imageVector = HugeIcons.PencilEdit01,
                contentDescription = stringResource(R.string.edit),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (deletable) {
            ItemActionMenu(
                actions =
                    listOf(
                        ItemAction(
                            text = stringResource(R.string.delete),
                            icon = HugeIcons.Delete01,
                            destructive = true,
                            onClick = onDelete,
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun DirItem(
    node: SkillFileNode.DirNode,
    depth: Int,
    onEdit: (SkillFile) -> Unit,
    onDelete: (SkillFile) -> Unit,
    readOnly: Boolean,
) {
    var expanded by rememberSaveable(node.relativePath) { mutableStateOf(false) }
    val arrowRotation by animateFloatAsState(targetValue = if (expanded) 0f else -90f)

    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .heightIn(min = 64.dp)
                    .padding(start = 16.dp + TreeIndent * depth, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CardGroupIcon(if (expanded) HugeIcons.FolderOpen else HugeIcons.Folder01)
            Text(
                text = node.name,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp),
            )
            Icon(
                imageVector = HugeIcons.ArrowDown01,
                contentDescription = null,
                modifier =
                    Modifier
                        .size(20.dp)
                        .rotate(arrowRotation),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column {
                FileTree(
                    nodes = node.children,
                    depth = depth + 1,
                    onEdit = onEdit,
                    onDelete = onDelete,
                    readOnly = readOnly,
                )
            }
        }
    }
}

@Composable
private fun SkillNameDialog(
    title: String,
    hint: String,
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    error: String? = null,
    isLoading: Boolean = false,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (!isLoading) name = it },
                    label = { Text(stringResource(R.string.skill_detail_new_name)) },
                    singleLine = true,
                    isError = error != null,
                    enabled = !isLoading,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank() && !isLoading,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isLoading) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isLoading) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun EditFileDialog(
    skillFile: SkillFile,
    readOnly: Boolean,
    remoteWarning: Boolean = false,
    initialContent: String,
    onDismiss: () -> Unit,
    onConfirm: (content: String) -> Unit,
) {
    var content by remember(skillFile.relativePath) { mutableStateOf(initialContent) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(skillFile.relativePath, fontFamily = FontFamily.Monospace) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (remoteWarning) {
                    Text(
                        text = stringResource(R.string.skill_detail_edit_remote_warning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                value = content,
                onValueChange = { if (!readOnly) content = it },
                readOnly = readOnly,
                label = { Text(stringResource(R.string.skill_detail_page_content)) },
                minLines = 10,
                maxLines = 20,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            if (!readOnly) {
                TextButton(onClick = { onConfirm(content) }) { Text(stringResource(R.string.skill_detail_page_save)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun AddFileDialog(
    onDismiss: () -> Unit,
    onConfirm: (fileName: String, content: String) -> Unit,
) {
    var fileName by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    val fileNameError = fileName.isNotBlank() && (fileName.contains('\\'))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.skill_detail_page_new_file)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text(stringResource(R.string.skill_detail_page_file_name)) },
                    placeholder = { Text("examples/basic.md", fontFamily = FontFamily.Monospace) },
                    supportingText = {
                        if (fileNameError) {
                            Text(
                                stringResource(R.string.skill_detail_page_file_name_invalid),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    },
                    isError = fileNameError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.skill_detail_page_content)) },
                    minLines = 6,
                    maxLines = 14,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(fileName.trim(), content) },
                enabled = fileName.isNotBlank() && !fileNameError,
            ) {
                Text(stringResource(R.string.skill_detail_page_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
