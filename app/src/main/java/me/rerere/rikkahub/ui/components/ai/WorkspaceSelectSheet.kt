package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.FolderCode
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.pages.extensions.workspace.statusLabel
import me.rerere.workspace.WorkspaceShellStatus

@Composable
internal fun WorkspaceSelectSheet(
    assistant: Assistant,
    workspaces: List<WorkspaceEntity>,
    onSelect: (String?) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
    onCreate: (() -> Unit)? = null,
    // 额外绑定（多选）：null = 不展示开关（子代理设置等单选场景）。
    extraWorkspaceIds: Set<String>? = null,
    onToggleExtra: ((String, Boolean) -> Unit)? = null,
    // 助手级排除：排除后助手不可见不可达，排除优先于绑定。
    excludedWorkspaceIds: Set<String> = emptySet(),
    onToggleExcluded: ((String, Boolean) -> Unit)? = null,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState =
            rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_select),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.padding(vertical = 8.dp),
            )

            Column(
                modifier =
                    Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // 不绑定
                WorkspaceSelectRow(
                    title = stringResource(R.string.workspace_no_binding),
                    selected = assistant.workspaceId == null,
                    onClick = { onSelect(null) },
                )
                if (extraWorkspaceIds != null) {
                    Text(
                        text = stringResource(R.string.workspace_extra_binding_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                if (extraWorkspaceIds != null) {
                    Text(
                        text = stringResource(
                            R.string.workspace_binding_counts,
                            extraWorkspaceIds.size,
                            excludedWorkspaceIds.size,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                // 工具下发只看主区：无主区或主区未就绪时工作区工具不下发，额外绑定也用不了，明示依赖。
                if (extraWorkspaceIds != null) {
                    val mainWorkspace = workspaces.firstOrNull { it.id == assistant.workspaceId?.toString() }
                    if (mainWorkspace == null || mainWorkspace.shellStatus != WorkspaceShellStatus.READY.name) {
                        Text(
                            text = stringResource(R.string.workspace_tools_need_main_ready),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }
                workspaces.forEach { workspace ->
                    val isMain = workspace.id == assistant.workspaceId?.toString()
                    val isExcluded = workspace.id in excludedWorkspaceIds
                    WorkspaceSelectRow(
                        title = workspace.name,
                        status = if (isExcluded) {
                            stringResource(R.string.workspace_excluded_desc)
                        } else {
                            workspace.statusLabel()
                        },
                        // 行图标按类型区分，与工作区列表页同口径：SSH 用云服务器、本地用代码文件夹。
                        // 以前全行都是同一个 Codesandbox，同名工作区分不清本地还是 SSH。
                        icon = if (workspace.isSsh() || workspace.isSandbox()) {
                            HugeIcons.CloudServer
                        } else {
                            HugeIcons.FolderCode
                        },
                        selected = isMain && !isExcluded,
                        excluded = isExcluded,
                        onToggleExcluded = if (onToggleExcluded != null) {
                            { onToggleExcluded(workspace.id, !isExcluded) }
                        } else {
                            null
                        },
                        onClick = { if (!isExcluded) onSelect(workspace.id) },
                        // 本地/远程/沙箱均可开关多选为额外绑定；主区本身不再叠加。
                        extraChecked = if (extraWorkspaceIds != null && !isMain && !isExcluded) {
                            workspace.id in extraWorkspaceIds
                        } else {
                            null
                        },
                        onExtraCheckedChange = { checked ->
                            onToggleExtra?.invoke(workspace.id, checked)
                        },
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // 新建工作区：直达创建（管理页打开即弹出类型选择），不用先退出、
            // 去管理页新建、再回来重选。
            if (onCreate != null) {
                ListItem(
                    leadingContent = {
                        Icon(HugeIcons.Add01, contentDescription = null)
                    },
                    headlineContent = {
                        Text(stringResource(R.string.workspace_page_create))
                    },
                    trailingContent = {
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier =
                        Modifier
                            .clip(MaterialTheme.shapes.large)
                            .clickable { onCreate() },
                )
            }

            // 管理工作区
            ListItem(
                leadingContent = {
                    Icon(HugeIcons.Codesandbox, contentDescription = null)
                },
                headlineContent = {
                    Text(stringResource(R.string.workspace_manage))
                },
                trailingContent = {
                    Icon(
                        imageVector = HugeIcons.ArrowRight01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier =
                    Modifier
                        .clip(MaterialTheme.shapes.large)
                        .clickable { onManage() },
            )
        }
    }
}

@Composable
private fun WorkspaceSelectRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    status: String? = null,
    icon: ImageVector = HugeIcons.Codesandbox,
    extraChecked: Boolean? = null,
    onExtraCheckedChange: (Boolean) -> Unit = {},
    excluded: Boolean = false,
    onToggleExcluded: (() -> Unit)? = null,
) {
    ListItem(
        leadingContent = {
            Icon(icon, contentDescription = null)
        },
        headlineContent = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent =
            status?.let {
                {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
        trailingContent =
            when {
                extraChecked != null || onToggleExcluded != null -> {
                    {
                        Row {
                            if (onToggleExcluded != null) {
                                IconButton(onClick = onToggleExcluded) {
                                    Icon(
                                        imageVector = if (excluded) HugeIcons.ViewOff else HugeIcons.View,
                                        contentDescription = stringResource(
                                            if (excluded) {
                                                R.string.workspace_excluded
                                            } else {
                                                R.string.workspace_exclude
                                            },
                                        ),
                                        tint = if (excluded) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                            if (extraChecked != null) {
                                Switch(
                                    checked = extraChecked,
                                    onCheckedChange = onExtraCheckedChange,
                                )
                            }
                        }
                    }
                }

                selected -> {
                    {
                        Icon(
                            imageVector = HugeIcons.Tick02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                else -> null
            },
        colors =
            ListItemDefaults.colors(
                containerColor =
                    if (selected) {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    } else {
                        Color.Transparent
                    },
            ),
        modifier =
            Modifier
                .clip(MaterialTheme.shapes.large)
                .clickable { onClick() },
    )
}
