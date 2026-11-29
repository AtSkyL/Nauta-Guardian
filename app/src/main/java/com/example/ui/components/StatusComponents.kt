package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme

enum class BadgeTone {
  SUCCESS,
  WARNING,
  ERROR,
  INFO,
  NEUTRAL,
}

@Composable
fun StatusPill(
  label: String,
  tone: BadgeTone,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
) {
  val (fg, bg) =
    when (tone) {
      BadgeTone.SUCCESS ->
        NautaTheme.diagnostic.success to NautaTheme.diagnostic.successContainer
      BadgeTone.WARNING ->
        NautaTheme.diagnostic.warning to NautaTheme.diagnostic.warningContainer
      BadgeTone.ERROR -> NautaTheme.diagnostic.error to NautaTheme.diagnostic.errorContainer
      BadgeTone.INFO -> NautaTheme.diagnostic.info to NautaTheme.diagnostic.infoContainer
      BadgeTone.NEUTRAL ->
        MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceVariant
    }

  Surface(
    color = bg,
    shape = RoundedCornerShape(50),
    modifier = modifier,
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
      if (icon != null) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = fg,
          modifier = Modifier.size(14.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
      } else {
        Box(
          modifier =
            Modifier.size(7.dp)
              .clip(CircleShape)
              .background(fg),
        )
        Spacer(modifier = Modifier.width(6.dp))
      }
      Text(
        text = label,
        color = fg,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun TelemetrySectionCard(
  title: String,
  subtitle: String? = null,
  icon: ImageVector,
  modifier: Modifier = Modifier,
  headerTrailing: (@Composable () -> Unit)? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    shape = MaterialTheme.shapes.medium,
    modifier =
      modifier
        .fillMaxWidth()
        .border(
          width = 1.dp,
          color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
          shape = MaterialTheme.shapes.medium,
        ),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.weight(1f),
        ) {
          Box(
            contentAlignment = Alignment.Center,
            modifier =
              Modifier.size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
          ) {
            Icon(
              imageVector = icon,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimaryContainer,
              modifier = Modifier.size(20.dp),
            )
          }
          Spacer(modifier = Modifier.width(12.dp))
          Column {
            Text(
              text = title,
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
              Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
        if (headerTrailing != null) {
          Spacer(modifier = Modifier.width(8.dp))
          headerTrailing()
        }
      }
      content()
    }
  }
}

@Composable
fun TelemetryKeyValueRow(
  label: String,
  value: String,
  monoValue: Boolean = false,
  valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.Top,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.weight(0.42f).padding(end = 8.dp),
    )
    Text(
      text = value,
      style =
        if (monoValue) {
          MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily)
        } else {
          MaterialTheme.typography.bodySmall
        },
      fontWeight = FontWeight.Medium,
      color = valueColor,
      modifier = Modifier.weight(0.58f),
    )
  }
}
