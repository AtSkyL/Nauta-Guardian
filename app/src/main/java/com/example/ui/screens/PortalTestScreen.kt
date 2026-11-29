package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Login
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.SessionQueryResult
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme

@Composable
fun PortalTestScreen(
  uiState: NautaGuardianUiState,
  onPortalUrlChanged: (String) -> Unit,
  onInspectPortal: () -> Unit,
  onUsernameChanged: (String) -> Unit,
  onPasswordChanged: (String) -> Unit,
  onClearCredentials: () -> Unit,
  onRunAuthTest: () -> Unit,
  onQuerySession: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val scrollState = rememberScrollState()
  var passwordVisible by rememberSaveable { mutableStateOf(false) }

  Column(
    modifier = modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    // Section 1: Portal Inspection
    TelemetrySectionCard(
      title = "1. Inspección del Portal NAUTA",
      subtitle = "Captura redirecciones, TLS, cookies (sin valores) y formularios reales",
      icon = Icons.Outlined.Search,
    ) {
      OutlinedTextField(
        value = uiState.portalUrlInput,
        onValueChange = onPortalUrlChanged,
        label = { Text("URL de entrada del portal") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("portal_url_input"),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        StatusPill(
          label = "TLS estricto activo",
          tone = BadgeTone.SUCCESS,
          icon = Icons.Outlined.Security,
        )
        StatusPill(
          label = "Sin secretos en logs",
          tone = BadgeTone.INFO,
          icon = Icons.Outlined.Lock,
        )
      }

      Button(
        onClick = onInspectPortal,
        enabled = !uiState.isInspectingPortal,
        modifier =
          Modifier.fillMaxWidth()
            .minimumInteractiveComponentSize()
            .testTag("inspect_portal_button"),
      ) {
        if (uiState.isInspectingPortal) {
          CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text("Inspeccionando portal…")
        } else {
          Icon(imageVector = Icons.Outlined.Search, contentDescription = null)
          Spacer(modifier = Modifier.width(8.dp))
          Text("Inspeccionar Portal HTTP")
        }
      }

      when (val insp = uiState.portalInspectionResult) {
        null -> {
          Text(
            text =
              "Ejecuta la inspección conectado a la red Wi-Fi NAUTA para descubrir el flujo HTTP real antes de enviar credenciales.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        is PortalInspectionResult.TlsError -> {
          StatusPill(label = "Error TLS", tone = BadgeTone.ERROR)
          Text(
            text = "${insp.reason} ${insp.certificateIssue ?: ""}".trim(),
            style = MaterialTheme.typography.bodySmall,
            color = NautaTheme.diagnostic.error,
          )
        }
        is PortalInspectionResult.NetworkError -> {
          StatusPill(label = "Portal inaccesible (${insp.causeType})", tone = BadgeTone.ERROR)
          Text(
            text = insp.message,
            style = MaterialTheme.typography.bodySmall,
            color = NautaTheme.diagnostic.error,
          )
        }
        is PortalInspectionResult.Success -> {
          val report = insp.report
          val statusTone =
            when (report.verificationStatus) {
              ProtocolVerificationStatus.OBSERVED_FORM_READY -> BadgeTone.SUCCESS
              ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE -> BadgeTone.INFO
              ProtocolVerificationStatus.OBSERVED_NO_FORM,
              ProtocolVerificationStatus.PENDING_LIVE_CAPTURE, -> BadgeTone.WARNING
            }

          StatusPill(label = report.verificationStatus.name, tone = statusTone)
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
          TelemetryKeyValueRow(
            label = "HTTP final",
            value = "${report.finalHttpStatus} • ${report.finalUrlWithoutQuery}",
            monoValue = true,
          )
          TelemetryKeyValueRow(label = "TLS", value = report.tlsObservation.summary)
          TelemetryKeyValueRow(
            label = "Redirecciones",
            value = "${report.redirectChain.size} salto(s)",
          )
          TelemetryKeyValueRow(
            label = "Cookies (nombres)",
            value =
              if (report.cookieNamesOnly.isEmpty()) "Ninguna"
              else report.cookieNamesOnly.joinToString(", "),
            monoValue = true,
          )
          report.forms.forEachIndexed { idx, form ->
            Surface(
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Text(
                  text = "Formulario #$idx • ${form.method} ${form.actionUrl ?: "(sin action)"}",
                  style =
                    MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                )
                Text(
                  text =
                    "Campos: ${form.fields.joinToString { "${it.name}(${it.type})" }}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          report.missingEvidenceNote?.let { note ->
            Text(
              text = "Nota: $note",
              style = MaterialTheme.typography.bodySmall,
              color = NautaTheme.diagnostic.warning,
            )
          }
        }
      }
    }

    // Section 2: Experimental NautaClient Auth Test
    TelemetrySectionCard(
      title = "2. Cliente NAUTA Experimental",
      subtitle = "Credenciales solo en memoria • Verificación real post-auth",
      icon = Icons.Outlined.Login,
    ) {
      OutlinedTextField(
        value = uiState.usernameInput,
        onValueChange = onUsernameChanged,
        label = { Text("Usuario NAUTA (solo prueba)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth().testTag("nauta_username_input"),
      )

      OutlinedTextField(
        value = uiState.passwordInput,
        onValueChange = onPasswordChanged,
        label = { Text("Contraseña (nunca se guarda ni registra)") },
        singleLine = true,
        visualTransformation =
          if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
          IconButton(
            onClick = { passwordVisible = !passwordVisible },
            modifier =
              Modifier.minimumInteractiveComponentSize().testTag("toggle_password_visibility"),
          ) {
            Icon(
              imageVector =
                if (passwordVisible) Icons.Outlined.VisibilityOff
                else Icons.Outlined.Visibility,
              contentDescription =
                if (passwordVisible) "Ocultar contraseña" else "Mostrar contraseña",
            )
          }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth().testTag("nauta_password_input"),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onRunAuthTest,
          enabled = !uiState.isAuthenticating,
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .testTag("run_auth_test_button"),
        ) {
          if (uiState.isAuthenticating) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Autenticando…")
          } else {
            Text("Probar Auth HTTP")
          }
        }
        OutlinedButton(
          onClick = onClearCredentials,
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("clear_credentials_button"),
        ) {
          Text("Limpiar")
        }
      }

      uiState.authResult?.let { res ->
        val (title, tone, description) =
          when (res) {
            is NautaAuthResult.Authenticated ->
              Triple(
                "Autenticación correcta (Internet verificada)",
                BadgeTone.SUCCESS,
                "Redirección final: ${res.redirectTarget ?: "N/A"}",
              )
            is NautaAuthResult.InvalidCredentials ->
              Triple("Credenciales rechazadas", BadgeTone.ERROR, res.reason)
            is NautaAuthResult.SessionAlreadyActive ->
              Triple(
                "Sesión ya activa",
                if (res.verifiedInternet) BadgeTone.SUCCESS else BadgeTone.WARNING,
                if (res.verifiedInternet) "Internet confirmada por sondas externas."
                else "Portal indica sesión activa, pero Internet no confirmada aún.",
              )
            is NautaAuthResult.UnexpectedResponse ->
              Triple(
                "Respuesta inesperada (HTTP ${res.httpStatus})",
                BadgeTone.WARNING,
                res.diagnosticSummary,
              )
            is NautaAuthResult.NetworkError ->
              Triple("Error de red (${res.causeType})", BadgeTone.ERROR, res.message)
            is NautaAuthResult.TlsError ->
              Triple("Error TLS", BadgeTone.ERROR, res.reason)
            is NautaAuthResult.ProtocolNotVerified ->
              Triple("Protocolo pendiente de inspección", BadgeTone.WARNING, res.message)
          }

        StatusPill(label = title, tone = tone)
        Text(
          text = description,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
    }

    // Section 3: Session Status & Remaining Time Investigation
    TelemetrySectionCard(
      title = "3. Consulta de Sesión y Tiempo",
      subtitle = "Solo reporta datos verificables del portal (sin estimaciones)",
      icon = Icons.Outlined.Timer,
    ) {
      OutlinedButton(
        onClick = onQuerySession,
        enabled = !uiState.isQueryingSession,
        modifier =
          Modifier.fillMaxWidth()
            .minimumInteractiveComponentSize()
            .testTag("query_session_button"),
      ) {
        Text(
          if (uiState.isQueryingSession) "Consultando…"
          else "Consultar Estado de Sesión",
        )
      }

      when (val sessionRes = uiState.sessionQueryResult) {
        null -> {
          Text(
            text =
              "Si el portal no expone tiempo restante de forma verificable en vivo, se reportará explícitamente como pendiente.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        is SessionQueryResult.StatusRetrieved -> {
          StatusPill(label = "Datos verificados del portal", tone = BadgeTone.SUCCESS)
          TelemetryKeyValueRow(
            label = "Estado",
            value = sessionRes.info.status.name,
          )
          TelemetryKeyValueRow(
            label = "Tiempo restante",
            value = sessionRes.info.remainingSeconds?.let { "${it}s" } ?: "No expuesto",
            monoValue = true,
          )
          TelemetryKeyValueRow(label = "Fuente", value = sessionRes.info.note)
        }
        is SessionQueryResult.UnsupportedOrPendingVerification -> {
          StatusPill(label = "Pendiente de verificación en vivo", tone = BadgeTone.WARNING)
          Text(
            text = sessionRes.reason,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
        is SessionQueryResult.NetworkError -> {
          StatusPill(label = "Error de red", tone = BadgeTone.ERROR)
          Text(text = sessionRes.message, style = MaterialTheme.typography.bodySmall)
        }
        is SessionQueryResult.TlsError -> {
          StatusPill(label = "Error TLS", tone = BadgeTone.ERROR)
          Text(text = sessionRes.reason, style = MaterialTheme.typography.bodySmall)
        }
      }
    }

    Spacer(modifier = Modifier.height(12.dp))
  }
}
