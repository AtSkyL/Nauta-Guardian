# Nauta Guardian — Informe Técnico Fase 1 (Prueba Técnica)

## 1. Stack y versiones verificadas

- **Lenguaje:** Kotlin `2.4.21`
- **Android Gradle Plugin (AGP):** `9.1.1` (`compileSdk = 36`, `minSdk = 24`, `targetSdk = 36`)
- **UI:** Jetpack Compose BOM `2024.09.00` + Material 3
- **HTTP:** Ktor Client `3.2.4` (`io.ktor:ktor-client-core`, `io.ktor:ktor-client-okhttp`)
- **Concurrencia:** Kotlin Coroutines `1.10.2`
- **Pruebas:** JUnit `4.13.2`, `kotlinx-coroutines-test` `1.10.2`, `io.ktor:ktor-client-mock` `3.2.4`, Robolectric `4.16.1`

---

## 2. Permisos y restricciones Android por versión (Detección Wi-Fi y SSID)

| Rango Android / API | Mecanismo implementado en `NetworkInspector` | Permisos / Requisitos del sistema | Restricciones conocidas |
| :--- | :--- | :--- | :--- |
| **Android 7.0 – 8.0 (API 24–26)** | `ConnectivityManager.NetworkCallback` + `WifiManager.connectionInfo` | `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | No exige ubicación para leer el SSID básico. |
| **Android 8.1 – 9 (API 27–28)** | `ConnectivityManager.NetworkCallback` + `WifiManager.connectionInfo` | `ACCESS_COARSE_LOCATION` o `ACCESS_FINE_LOCATION` + Servicios de ubicación activos | Sin permiso o con ubicación apagada, Android devuelve `<unknown ssid>`. |
| **Android 10 – 11 (API 29–30)** | `NetworkCapabilities.transportInfo` (`WifiInfo`) con fallback a `WifiManager.connectionInfo` | `ACCESS_FINE_LOCATION` + Servicios de ubicación activos | `ACCESS_COARSE_LOCATION` ya no basta para SSID en Android 10+. |
| **Android 12 – 16 (API 31–36)** | `ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)` + `NetworkCapabilities.transportInfo as? WifiInfo` | `ACCESS_FINE_LOCATION` (y `ACCESS_COARSE_LOCATION` declarados juntos) + Ubicación activa | `NEARBY_WIFI_DEVICES` (API 33+) no reemplaza ubicación para leer el SSID conectado; por ello se solicita ubicación en primer plano únicamente cuando el usuario la concede, sin `ACCESS_BACKGROUND_LOCATION`. |

### Normalización y comparación de SSID (`SsidUtils`)
- Elimina comillas externas (`"WIFI_ETECSA"` -> `WIFI_ETECSA`).
- Rechaza valores nulos, vacíos, `"0x"` y `"<unknown ssid>"` (sin distinguir mayúsculas/minúsculas).
- Compara de forma estricta contra el SSID objetivo configurado; nunca acepta otra red ni un SSID desconocido como coincidencia válida.

---

## 3. Inspección del portal `https://secure.etecsa.net:8443`

### Estado actual: **PENDIENTE DE VERIFICACIÓN EN CAMPO**

El desarrollo de esta Fase 1 se realizó en un entorno de compilación aislado sin acceso físico a un punto de acceso Wi-Fi de ETECSA (NAUTA). De acuerdo con la directriz estricta de la Fase 1 (**no inventar endpoints, parámetros ni formatos de respuesta**):

- **Qué está implementado y listo:**
  - `NautaClient.inspectPortal()` realiza una petición HTTP `GET` real sin desactivar TLS, registra cada salto `30x` (host/ruta sin querystring), captura nombres de cookies sin exponer valores y extrae dinámicamente etiquetas `<form>`, `action`, `method`, campos `<input>` y campos ocultos mediante `HtmlPortalParser`.
  - `NautaClient.authenticate()` exige haber ejecutado la inspección previa (o recibir un `AuthSubmissionPlan` explícito derivado de ella) antes de enviar credenciales, evitando asumir endpoints de terceros no verificados.
- **Evidencia faltante para cerrar la inspección del portal real:**
  1. Conectar un dispositivo Android con la app compilada a una red `WIFI_ETECSA` real.
  2. Abrir la pestaña **Portal** y pulsar **Inspeccionar Portal HTTP** contra `https://secure.etecsa.net:8443`.
  3. Exportar desde la pestaña **Informe** (botón **Copiar informe**, ya sanitizado) la cadena exacta de redirecciones, el certificado TLS observado, los nombres de cookies recibidas, los campos exactos del formulario HTML y las respuestas reales ante login exitoso, credenciales inválidas y sesión activa.

---

## 4. Comprobación real de Internet (`InternetChecker`)

- Sondas configurables independientes por defecto:
  1. `https://connectivitycheck.gstatic.com/generate_204` (espera HTTP `204` con cuerpo vacío)
  2. `https://clients3.google.com/generate_204` (espera HTTP `204` con cuerpo vacío)
  3. `https://cp.cloudflare.com/generate_204` (espera HTTP `204` con cuerpo vacío)
- **Regla anti-falso-positivo:** Una respuesta HTTP `200` en una sonda `204` o una respuesta HTML inesperada **nunca** se declara como `InternetAvailable`; se clasifica como `CaptivePortalDetected` o `UnexpectedHttp`.
- Timeouts breves (`connect=3500ms`, `request=4500ms`) y reintento acotado (`maxRetriesPerEndpoint=1`) para evitar bucles infinitos.

---

## 5. Matriz de resultados de pruebas

| Escenario | Cobertura automatizada (JVM + Ktor `MockEngine` / Robolectric) | Verificación en red real NAUTA | Resultado esperado y verificado en código |
| :--- | :--- | :--- | :--- |
| **1. Éxito (autenticación + Internet real)** | Verificado en `NautaClientTest` (`MockEngine`: inspección -> POST/GET -> sonda externa `204`) | **Pendiente de prueba en campo** | `NautaAuthResult.Authenticated(verifiedInternet = true)` solo tras confirmar `InternetAvailable`. |
| **2. Credenciales erróneas** | Verificado en `NautaClientTest` (`MockEngine` con mensaje de rechazo HTML) | **Pendiente de prueba en campo** | `NautaAuthResult.InvalidCredentials`; contraseña redactada en `DiagnosticLogger`. |
| **3. Sesión ya activa** | Verificado en `NautaClientTest` (`MockEngine` con página de sesión activa) | **Pendiente de prueba en campo** | `NautaAuthResult.SessionAlreadyActive` + verificación externa de conectividad. |
| **4. Portal inaccesible** | Verificado en `NautaClientTest` (`IOException` / `UnknownHostException` / timeout) | **Pendiente de prueba en campo** | `NautaAuthResult.NetworkError` o `PortalInspectionResult.NetworkError` sin reintentos infinitos. |
| **5. TLS fallido** | Verificado en `NautaClientTest` e `InternetCheckerTest` (`SSLPeerUnverifiedException` / `SSLHandshakeException`) | **Pendiente de prueba en campo** | `NautaAuthResult.TlsError` / `PortalInspectionResult.TlsError`; validación TLS jamás desactivada. |
| **6. Pérdida de red / Wi-Fi local sin Internet** | Verificado en `InternetCheckerTest`, `SsidUtilsTest` y `ExampleRobolectricTest` | **Pendiente de prueba en campo** | Distingue Wi-Fi desconectado, SSID distinto, enlace local sin Internet y portal cautivo. |

---

## 6. Limitaciones conocidas y decisión sobre el tiempo restante

### Limitaciones conocidas
1. **Protocolo en vivo pendiente:** Hasta no ejecutar la inspección desde una red ETECSA activa, los campos exactos del formulario actual y sus posibles tokens dinámicos (`CSRFHW`, `wlanuserip`, etc.) dependen de captura real mediante `inspectPortal()`.
2. **Restricciones de SSID en segundo plano:** En Android 10+, la lectura del SSID requiere permiso de ubicación concedido y ubicación del sistema activa. Esta Fase 1 no implementa servicio permanente en segundo plano (fuera de alcance).
3. **Intercepción TLS por portales HTTP:** Si un portal cautivo intercepta HTTPS con un certificado propio no confiable para el dominio de prueba, `InternetChecker` lo clasificará como `CaptivePortalDetected` / `TLS_FAILURE`, pero la entrada al portal debe apuntar al host oficial (`secure.etecsa.net:8443`).
4. **Resolución DNS post-autenticación (`UnknownHostException` en `secure.etecsa.net`):** En prueba real sobre `nauta_HogarA9C33E`, `secure.etecsa.net` resolvió antes/durante el login, pero tras validar Android la salida a Internet, `EtecsaQueryServlet` falló con `UnknownHostException` (patrón de DNS Privado/externo post-validación). `PortalAwareDns` mitiga este escenario resolviendo sobre el `Network` Wi-Fi y conservando caché efímera en memoria por generación de red Wi-Fi sin relajar TLS.
5. **Requisito de redirección cautiva y fallo en segunda consulta (`connection closed` / TTL de ETECSA):** En pruebas en vivo sobre `WIFI_ETECSA`, solo se obtiene contexto completo de sesión cuando el formulario se descubre vía redirección cautiva HTTP antes de abrir Internet (`302 -> /web/online.do` con `ATTRIBUTE_UUID`, `op`, `CSRFHW`, `wlanuserip`, `ssid`, `loggerId`, `domain`). Asimismo, en la segunda consulta `EtecsaQueryServlet` suele cerrar la conexión TLS (`SSLException: connection closed`, reproducido también manualmente en la página de ETECSA); la app trata este cierre transitorio sin perder `DataSession` y conserva en memoria el último snapshot válido (`lastValidSessionSnapshot`).

### Decisión sobre la consulta de tiempo restante de sesión
- **Decisión:** `RemainingTimeResult.Unavailable` por defecto; **no se infiere ni estima una duración fija**.
- `NautaClient.querySessionStatus()` separa conectividad externa (`ConnectivityOutcome`), condición de verificación (`ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION`) y los 4 estados únicos de `NautaSessionState` (`INTERNET_AVAILABLE_SESSION_UNVERIFIED`, `ACTIVE_VERIFIED`, `EXPIRED_VERIFIED`, `INCONCLUSIVE`). Véase el análisis completo en `docs/SUITETECSA_PROTOCOL_ANALYSIS.md`.

---

## 7. Instrucciones reproducibles para ejecutar pruebas

### Pruebas unitarias y Robolectric en desarrollo
```bash
gradle :app:testDebugUnitTest
```

### Validación en dispositivo físico conectado a NAUTA Wi-Fi
1. Instalar la APK de depuración en un dispositivo Android con ubicación activada.
2. En la pestaña **Monitor**, conceder permiso de ubicación, fijar el SSID objetivo (`WIFI_ETECSA` o el SSID del punto NAUTA) y pulsar **Comprobar Internet** antes de autenticar.
3. En la pestaña **Portal**, pulsar **Inspeccionar Portal HTTP** con `https://secure.etecsa.net:8443`.
4. Introducir credenciales de prueba temporales en memoria y pulsar **Probar Auth HTTP**.
5. En la pestaña **Informe**, pulsar **Copiar informe** para obtener el volcado sanitizado (sin contraseñas ni cookies) y completar la evidencia de campo antes de iniciar la Fase 2.
