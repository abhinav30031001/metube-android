package com.metube.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Subscriptions
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Subscriptions
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metube.player.ui.navigation.MeTubeRoutes
import com.metube.player.ui.navigation.MeTubeTab

@Composable
fun MeTubeBottomBar(
    currentRoute: String,
    isOnShorts: Boolean,
    onTabClick: (MeTubeTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = if (isOnShorts) Color.Black else MaterialTheme.colorScheme.background
    val selectedColor = if (isOnShorts) Color.White else MaterialTheme.colorScheme.onBackground
    val unselectedColor = if (isOnShorts) Color.White.copy(alpha = 0.65f) else MaterialTheme.colorScheme.onSurfaceVariant
    val dividerColor = if (isOnShorts) Color.White.copy(alpha = 0.14f) else MaterialTheme.colorScheme.outline

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(containerColor)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MeTubeTab.entries.forEach { tab ->
                val isSelected = currentRoute == tab.route
                val icon = when (tab.route) {
                    MeTubeRoutes.HOME -> if (isSelected) Icons.Filled.Home else Icons.Outlined.Home
                    MeTubeRoutes.SHORTS -> if (isSelected) MeTubeIcons.ShortsFilled else MeTubeIcons.ShortsOutlined
                    MeTubeRoutes.STUDIO -> if (isSelected) Icons.Filled.ContentCut else Icons.Outlined.ContentCut
                    MeTubeRoutes.SUBSCRIPTIONS -> if (isSelected) Icons.Filled.Subscriptions else Icons.Outlined.Subscriptions
                    else -> if (isSelected) Icons.Filled.VideoLibrary else Icons.Outlined.VideoLibrary
                }
                val tint = if (isSelected) selectedColor else unselectedColor
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                        }
                        .clickable { onTabClick(tab) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = tab.label,
                        tint = tint,
                        modifier = Modifier.size(21.dp)
                    )
                    Text(
                        text = tab.label,
                        color = tint,
                        fontSize = 10.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
