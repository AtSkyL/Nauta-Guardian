# Nauta Guardian — Investigación SuiteTECSA y Diseño Corregido de Sesión (Pre-Fase 2)

> **Estado de verificación:** Análisis documental y prototipo experimental en Kotlin **sin dependencias de SuiteTECSA** y **sin avanzar a Fase 2**. Todo endpoint, parámetro o formato heredado de SuiteTECSA se mantiene en condición **`PENDING_LIVE_VERIFICATION`** hasta completar las pruebas de campo obligatorias sobre `WIFI_ETECSA`.

---

## 1. Repositorios, Clases y Componentes Relevantes

| Proyecto de referencia | Clases / Módulos confirmados en documentación pública | Rol en el protocolo NAUTA | Alcance y límite de evidencia |
| :--- | :--- | :--- | :--- |
| **`suitetecsa/sdk-kotlin`** (`io.github.suitetecsa.sdk:kotlin`) | Paquete `io.github.suitetecsa.sdk.access`: **`AccessClient`**, `AccessClient.Builder`, **`DataSession`** | `isConnected`, `connect(user, pass) -> DataSession`, `getRemainingTime(dataSession)`, `disconnect(dataSession)` | Firmas y uso público confirmados; los cuerpos internos privados y la vigencia exacta de campos frente al portal actual requieren captura en vivo. |
| **`suitetecsa/suitetecsa-sdk-python`** | Módulo `suitetecsa_core`: **`NautaClient`**, **`DefaultNautaSession`**, **`DefaultNautaScrapper`** | Encapsula `requests.Session` + `BeautifulSoup`; `connect()`, propiedad **`remaining_time`**, `disconnect()` | Arquitectura de sesión y scraping confirmada en ejemplos oficiales; los selectores y endpoints concretos dependen del HTML vivo. |
| **`PyLibSuitETECSA`** (PyPI) | Empaquetado Python de **`NautaClient`** y utilidades del ecosistema SuiteTECSA | Expone las mismas operaciones sobre portal cautivo (`connect`, `remaining_time`, `disconnect`) y portal de usuario | Equivalente distribuido en PyPI; no aporta un endpoint oficial documentado distinto al scraping HTTP. |
| **`suitetecsa/nauta-connect`** (archivado) | Predecesor Kotlin/Java orientado a conexión NAUTA | Automatización temprana de login/logout y consulta de estado que evolucionó hacia `sdk-kotlin` | Repositorio archivado (solo lectura); sus referencias históricas a servlets deben revalidarse contra el portal actual. |

---

## 2. Respuesta a los 7 Objetivos de Investigación

1. **`AccessClient.isConnected`**: En `sdk-kotlin`, consulta si el dispositivo está bajo bloqueo del portal cautivo de ETECSA (`false` cuando permanece interceptado esperando autenticación). En nuestro análisis, colapsar conectividad y sesión en un único booleano resulta ambiguo porque Internet podría llegar por otra interfaz o sufrir un timeout transitorio.
2. **`AccessClient.connect`**: Realiza petición inicial al portal cautivo para capturar cookies y campos ocultos del formulario HTML, envía las credenciales al servlet de autenticación y construye un objeto **`DataSession`** cuando interpreta éxito.
3. **Construcción y conservación de `DataSession`**: En `sdk-kotlin`, `DataSession` encapsula en memoria los identificadores/contexto capturados tras `connect` y debe entregarse explícitamente a `getRemainingTime(dataSession)` y `disconnect(dataSession)`. En nuestro prototipo se mantiene **únicamente efímero en memoria** (sin persistencia en disco en esta etapa).
4. **`getRemainingTime` y petición HTTP reconstruida**: En las implementaciones clásicas del ecosistema NAUTA se reconstruye mediante petición HTTP (`POST`/`GET`) al servlet de consulta (históricamente referido como `/EtecsaQueryServlet`, típicamente con operación tipo `op=getLeftTime`), acompañada de cookies de sesión y tokens del formulario. **Condición:** no se copia como compatible sin verificación real sobre `WIFI_ETECSA`.
5. **Cookies, parámetros, identificadores y tokens**:
   - **Observados en referencias iniciales / inspección HTML base:** `JSESSIONID` (cookie de sesión Java/Tomcat), `CSRFHW` (token anti-CSRF en campo oculto), `wlanuserip` (IP local asignada en la red inalámbrica).
   - **Heredados de literatura SuiteTECSA/ETECSA aún NO confirmados en nuestro portal:** `ATTRIBUTE_UUID`, `loggerId`, `wlanacname`. No deben asumirse como existentes hasta observarlos en una captura real.
6. **Determinación de sesión activa**: SuiteTECSA combina comprobación contra el portal/red (`isConnected`) con respuestas HTML/texto del portal de estado o servlet de consulta (`getRemainingTime`). Si el servlet deja de responder o cambia el formato, ese acoplamiento puede generar falsos negativos.
7. **Comparación con `NautaClient.remaining_time` en Python**: En `suitetecsa-sdk-python`, `DefaultNautaSession` envuelve `requests.Session` (manteniendo cookies en memoria automáticamente entre llamadas) y `DefaultNautaScrapper` analiza el HTML mediante `BeautifulSoup`, exponiendo `client.remaining_time` como propiedad sin requerir que el usuario pase manualmente `DataSession` como en Kotlin.

---

## 3. Flujo HTTP Reconstruido (Referencia vs. Nauta Guardian)

```
┌──────────────────────────────────────────────────────────────────────────────┐
│        FLUJO HISTÓRICO RECONSTRUIDO (REFERENCIAS SUITETECSA - NO VERIFICADO) │
└──────────────────────────────────────────────────────────────────────────────┘
  1. Verificación inicial: GET portal / sonda ─► detecta redirección cautiva
  2. Login: GET portal (captura Set-Cookie + ocultos HTML)
            └─► POST formulario de autenticación ─► sesión en portal
  3. Consulta tiempo: GET/POST servlet de consulta (con cookies + campos sesión)
            └─► Respuesta texto/HTML con HH:MM:SS o mensaje de sesión inválida
```

---

## 4. Modelo `DataSession` Revisado (Observacional y Efímero en Memoria)

De acuerdo con las correcciones de diseño:
- **Sin persistencia en disco** en esta etapa (solo memoria).
- **Sin `username`** en `DataSession` salvo que una captura futura demuestre que una consulta posterior lo exige.
- **Sin propiedades obligatorias hipotéticas**: los campos capturados se almacenan en una colección dinámica (`capturedFields: Map<String, CapturedProtocolField>`) etiquetando estrictamente su procedencia:
  - `FieldOrigin.OBSERVED_CURRENT_PORTAL`: capturado directamente del HTML o query string del portal actual (p. ej. `CSRFHW` o `wlanuserip` si aparecen en el formulario real).
  - `FieldOrigin.INHERITED_SUITETECSA_UNVERIFIED`: candidatos históricos conocidos de SuiteTECSA (p. ej. `ATTRIBUTE_UUID`) **nunca insertados como observados** si no aparecieron en la respuesta real.
- **`observedCookieNames`**: conserva solo los nombres para diagnóstico/reporte, mientras los valores reales viven únicamente dentro de `CookiesStorage` en memoria y se redactan en `DiagnosticLogger` mediante `LogSanitizer`.

---

## 5. Investigación del Almacenamiento de Cookies en Ktor (`AcceptAllCookiesStorage`)

Se verificó mediante pruebas automatizadas sobre Ktor `3.2.4` (`HttpCookies` + `AcceptAllCookiesStorage` inyectable en memoria en `NautaClient`):

1. **Captura de `Set-Cookie` y reenvío de `Cookie`**: `AcceptAllCookiesStorage` almacena los pares nombre/valor reales recibidos (incluyendo respuestas `302` dentro de nuestro bucle manual `followRedirects = false`) y los reenvía automáticamente en la cabecera `Cookie` de peticiones posteriores.
2. **Alcance conforme a RFC 6265 (sin aislamiento artificial por puerto)**:
   - **Dominio (`Domain`)**: coincide con el host autorizado; excluye otros hosts.
   - **Ruta (`Path`)**: respeta el prefijo de ruta (p. ej. `Path=/portal` envía a `/portal/query` y excluye `/other/page`).
   - **Atributo `Secure`**: si la cookie lleva `Secure`, Ktor la envía sobre `https://` y **la omite** sobre `http://` plano.
   - **Puerto `:8443`**: las cookies HTTP no se delimitan por puerto; no se añade ningún filtro artificial por `:8443` y se conserva la cookie según dominio/ruta/esquema.
3. **Reutilización entre instancias de `HttpClient`**:
   - Inyectar un `CookiesStorage` compartido en memoria permite que una segunda instancia de `NautaClient`/`HttpClient` conserve y reenvíe `JSESSIONID` sin escribir secretos en disco.
   - Crear una segunda instancia con almacenamiento aislado pierde las cookies en memoria.
   - **Nota técnica:** Que dos instancias compartan almacenamiento en memoria no sustituye validar en `WIFI_ETECSA` cuánto tiempo mantiene el servidor de ETECSA válida la cookie `JSESSIONID` ni si exige parámetros adicionales en el cuerpo/query.

---

## 6. Máquina de Estados Única, Diferencias y Prevención de Reautenticaciones

### 6.1 Separación de Dimensiones y Único Enum de 4 Estados (`NautaSessionState`)

- **Eje 1 — Conectividad (`ConnectivityOutcome`):** `HTTP_204_VERIFIED`, `CAPTIVE_INTERCEPTED`, `TIMEOUT_OR_NETWORK_FAILURE`, `UNKNOWN`. Un **timeout** nunca concluye automáticamente ausencia definitiva de Internet ni expiración.
- **Eje 2 — Condición de protocolo (`ProtocolVerificationCondition`):** `PENDING_LIVE_VERIFICATION` frente a `VERIFIED_IN_FIELD` (nunca un estado de sesión adicional).
- **Eje 3 — Tiempo restante (`RemainingTimeResult`):** `Confirmed(remainingSeconds, portalSource)` o `Unavailable(reason)`. Jamás se calcula localmente como dato del servidor.
- **Máquina de estados única (`NautaSessionState`)**:

```
  ┌─────────────────────────────────────────────────────────────────────────┐
  │                 MÁQUINA DE ESTADOS ÚNICA (SIN CONTRADICCIONES)          │
  └─────────────────────────────────────────────────────────────────────────┘
   • Portal confirma sesión activa (sin redirección cautiva contradictoria)
     ➔ ACTIVE_VERIFIED                    (Reauth automática: BLOQUEADA)

   • Portal confirma expiración (sin HTTP 204 contradictorio)
     ➔ EXPIRED_VERIFIED                   (Único estado que HABILITA reauth)

   • HTTP 204 OK + portal sin confirmación / endpoint no responde / pendiente
     ➔ INTERNET_AVAILABLE_SESSION_UNVERIFIED
       └─► Reauth automática: BLOQUEADA (esperar + reintento limitado)

   • Timeout, error de red, respuesta HTTP inesperada o evidencia contradictoria
     ➔ INCONCLUSIVE                       (Reauth automática: BLOQUEADA)
```

### 6.2 Guardia contra Reautenticaciones Simultáneas o Repetidas y Decisión Futura

- **Política limitada de reintentos de consulta (`maxSessionQueryRetries`):** cuando un endpoint experimental/observado falla por error transitorio de red, se reintenta un máximo acotado; si agota intentos mientras `204` responde bien, conserva `INTERNET_AVAILABLE_SESSION_UNVERIFIED` y **no** inicia autenticación.
- **Exclusión mutua y cooldown (`Mutex` + `duplicateAuthCooldownMs`):** impide peticiones de autenticación paralelas o repetidas en ráfaga. `attemptAutoReauthIfAllowed(...)` solo autoriza `authenticate(...)` si el estado evaluado es `EXPIRED_VERIFIED` y no hay cooldown/operación activa.
- **Decisión futura documentada (Recuperación manual):** Si en versiones futuras el portal cambia y la consulta no logra confirmar `EXPIRED_VERIFIED`, se preverá una acción explícita de **recuperación manual iniciada por el usuario** para evitar quedar bloqueado indefinidamente. En este prototipo no existe reautenticación automática fuera de `EXPIRED_VERIFIED`.

### 6.3 Diferencias Clave con la Implementación Anterior de Fase 1

| Aspecto | Implementación inicial Fase 1 | Prototipo experimental corregido |
| :--- | :--- | :--- |
| **Estados de sesión** | `SessionStatus` (`ACTIVE`/`INACTIVE`/`UNKNOWN`) mezclaba `internetVerified` con `ACTIVE` | Único enum `NautaSessionState` de 4 estados; HTTP 204 jamás produce `ACTIVE_VERIFIED` |
| **Conectividad y timeouts** | Evaluados aparte, pero acoplados en `authenticate()` | `ConnectivityOutcome` separado; timeout -> `INCONCLUSIVE`, nunca falta definitiva ni expiración |
| **Modelo `DataSession`** | Inexistente; solo `AuthSubmissionPlan` + `NautaSessionInfo` | `DataSession` efímera en memoria sin `username`, con `FieldOrigin` por campo observado |
| **Cookies en Ktor** | Solo listaba nombres de cookies | `CookiesStorage` inyectable/compartible + pruebas de `Domain`, `Path`, `Secure`, `30x` y `:8443` |
| **Reintentos y reauth** | Sin política acotada de reconsulta ni `Mutex` anti-duplicados | Política limitada de reintentos en consulta + `Mutex`/cooldown + bloqueo fuera de `EXPIRED_VERIFIED` |

---

## 7. Pruebas Automatizadas vs. Pruebas de Campo Obligatorias

### Categoría A — Pruebas automatizadas ejecutadas (`MockEngine` + JVM)

> **Alcance:** Verifican nuestra máquina de estados, parsing de respuestas, gestión de cookies Ktor, reintentos acotados y prevención de autenticaciones duplicadas/simultáneas. **No** demuestran compatibilidad real con el portal activo de ETECSA.

- `NautaSessionStateMachineTest`: verifica los 4 estados únicos, separación frente a `ConnectivityOutcome`, manejo seguro de timeouts y bloqueo de reautenticación fuera de `EXPIRED_VERIFIED`.
- `KtorCookieLifecycleTest`: verifica captura de `Set-Cookie`, reenvío de `Cookie`, `Domain`, `Path`, `Secure`, redirecciones `30x`, puerto `:8443` sin aislamiento artificial y reutilización compartida de `AcceptAllCookiesStorage` entre clientes en memoria.
- `HtmlPortalParserTest`: verifica extracción dinámica, origen `OBSERVED_CURRENT_PORTAL`, detección de expiración y ausencia de asunción de `ATTRIBUTE_UUID`.
- `NautaClientTest`: verifica `INTERNET_AVAILABLE_SESSION_UNVERIFIED` con bloqueo de reautenticación cuando el endpoint de consulta falla y `204` responde bien, recuperación dentro del límite de reintentos, bloqueo de peticiones simultáneas y cooldown anti-duplicados.

### Categoría B — Pruebas de campo obligatorias sobre `WIFI_ETECSA` / `nauta_Hogar` real

| # | Escenario obligatorio en campo | Qué debe comprobarse en vivo | Estado actual en dispositivo real |
| :--- | :--- | :--- | :--- |
| 1 | **Sesión NAUTA activa** | Inspección + login real; campos exactos devueltos (`JSESSIONID`, `CSRFHW`, `wlanuserip`, presencia o ausencia de `ATTRIBUTE_UUID`), supervivencia de cookies en memoria y consulta de tiempo restante real | **Avance en `nauta_HogarA9C33E`:** `PortalAwareDns` eliminó el `UnknownHostException` y `EtecsaQueryServlet` respondió HTTP `200` con `'errorop'`. En esa captura `LoginServlet` devolvió `Bienvenido` (`2` formularios) sin exponer `ATTRIBUTE_UUID`. Se añadió seguimiento automático de redirecciones HTML/JS y de `successpage` (`/nauta_etecsa/OnlineURL/pc_index.jsp`) más extracción sanitizada de `<script>`/`alert()` para capturar la página final tras autenticar. |
| 2 | **Sesión NAUTA expirada** | Respuesta HTTP y HTML/texto real del portal cuando la cuenta/sesión expira; confirmar transición real a `EXPIRED_VERIFIED` | **Pendiente de ejecución en campo** |
| 3 | **Portal inaccesible** | Comportamiento real sin acceso a `secure.etecsa.net:8443`; confirmar `INCONCLUSIVE` / `NetworkError` sin bucles infinitos | **Observado parcialmente** (`ConnectException` / `ConnectTimeoutException` previos manejados limpiamente) |
| 4 | **Internet disponible sin confirmación de sesión** | Conectividad externa `204` activa mientras el endpoint de consulta no responde o sigue sin verificar; confirmar `INTERNET_AVAILABLE_SESSION_UNVERIFIED` y cero reautenticaciones | **Verificado en campo (`nauta_HogarA9C33E`):** ante fallos de consulta o `'errorop'` (`INCONCLUSIVE`), la app mantuvo el bloqueo estricto de reautenticación automática (`BLOCKED_INCONCLUSIVE` / `BLOCKED_INTERNET_AVAILABLE_WAIT`). |
| 5 | **Recuperación después de un fallo temporal** | Interrupción breve seguida de recuperación de enlace; confirmar reconsulta acotada sin disparos duplicados ni pérdida de estado limpio | **Pendiente de revalidación en campo** |

---

## 8. Hallazgos en Vivo y Limitaciones Pendientes de Verificación

1. **DNS post-autenticación resuelto (`PortalAwareDns`):** En las capturas sobre `nauta_HogarA9C33E` y `WIFI_ETECSA`, `https://secure.etecsa.net:8443/EtecsaQueryServlet` resolvió correctamente tras validar la red con TLS estricto.
2. **Prerrequisito de descubrimiento vía redirección cautiva (confirmado en campo):** Solo es posible consultar la sesión posteriormente si el formulario se descubre vía redirección cautiva HTTP (antes de abrir Internet `204`) y el login completa la redirección `302 -> /web/online.do` capturando `ATTRIBUTE_UUID`. Si ya existe salida `204` o se re-inspecciona directamente `https://secure.etecsa.net:8443`, el portal entrega un formulario sin parámetros de sesión del router ni `ATTRIBUTE_UUID`.
3. **Claves reales de `getLeftTime` observadas en `https://secure.etecsa.net:8443/web/online.do`:** La extracción de `<script>` en vivo reveló exactamente las claves usadas por el portal actual: `urlParam`, `op`, `ATTRIBUTE_UUID`, `CSRFHW`, `wlanuserip`, `ssid`, `loggerId`, `domain` (con `username` ausente del script principal y probado solo como fallback transitorio en `'errorop'`). `NautaClient` incluye ahora `ssid` y `domain` cuando fueron observados.
4. **Fallo de segunda consulta por cierre TLS del servidor ETECSA (`SSLException: connection closed` / TTL):** Verificado manualmente también desde la propia página web de ETECSA; la segunda consulta suele fallar por cierre de conexión TLS del portal. Para evitar perder datos buenos:
   - `portalEngine` usa `ConnectionPool(0, 1, TimeUnit.MILLISECONDS)` evitando reutilizar sockets TLS cerrados por ETECSA.
   - `NautaClient` trata cierres transitorios de socket (`connection closed` sin fallo de certificado/confianza) como error de red reintentable, preservando `DataSession`.
   - `NautaGuardianUiState` conserva `lastValidSessionSnapshot` en memoria (UI e informe sanitizado) para que una segunda consulta fallida no borre el último estado válido, tiempo restante ni `ATTRIBUTE_UUID` capturado.
5. **Recuperación manual y Fase 2:** Fuera del alcance actual; se mantiene `PENDING_LIVE_VERIFICATION` hasta observar una respuesta `HH:MM:SS` real iniciando desde redirección cautiva HTTP.
