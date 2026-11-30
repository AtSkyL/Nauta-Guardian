# Nauta Guardian — Fase 2: Arquitectura, Límites Android y Pruebas Manuales

## 1. Arquitectura implementada (Fase 2)

- **`NautaClient`** (`core/nauta`): conserva íntegro el protocolo validado en Fase 1 (descubrimiento por redirección cautiva HTTP, TLS estricto de plataforma, cookies en memoria y consulta experimental `EtecsaQueryServlet`).
- **`WifiMonitor` / `NetworkInspector`** (`android/network`): escucha eventos Wi-Fi mediante `ConnectivityManager.NetworkCallback` (`FLAG_INCLUDE_LOCATION_INFO` en API 31+) y compara estrictamente el SSID normalizado contra el SSID objetivo.
- **`ConnectivityChecker`** (`core/connectivity`): envuelve `InternetChecker` (múltiples sondas `204` sin aceptar HTTP `200` ciegamente) y aplica tolerancia a fallos puntuales (2 fallos consecutivos requeridos para declarar caída cuando ya existía conexión).
- **`ConnectionCoordinator`** (`core/coordinator`): máquina de estados única de 10 estados (`WIFI_DISCONNECTED`, `WRONG_SSID`, `CHECKING_CONNECTIVITY`, `CONNECTED_NO_INTERNET`, `CAPTIVE_PORTAL_DETECTED`, `AUTHENTICATING`, `CONNECTED`, `SESSION_EXPIRED`, `RETRY_WAIT`, `ERROR`) con `Mutex` anti-duplicados, bloqueo absoluto si el SSID no coincide o es desconocido, y política `RetryPolicy` (backoff exponencial acotado 15s–300s + mínimo 20s entre intentos).
- **`SessionTracker`** (`core/nauta`): mide tiempo transcurrido mediante reloj monotónico (`SystemClock.elapsedRealtime()`) y muestra el tiempo restante únicamente si el portal lo confirma (`RemainingTimeResult.Confirmed`); en caso contrario muestra `"No disponible"`.
- **`DataStoreSettingsStore`** (`android/storage`): persiste preferencias no secretas (SSID objetivo, reconexión automática, intervalo 30–300s, notificaciones).
- **`EncryptedFileCredentialStore` + `AndroidKeystoreCipher`** (`core/security`, `android/security`): cifra usuario y contraseña con AES-256-GCM usando una clave no exportable en `AndroidKeyStore`, con exclusión explícita de `backup_rules.xml` y `data_extraction_rules.xml`.
- **`GuardianMonitorService` + `GuardianNotifier`** (`android/service`, `android/notifications`): servicio en primer plano `dataSync` mientras la automatización está activa y avisos sin secretos.

---

## 2. Comportamiento documentado ante eventos del sistema

| Evento | Comportamiento implementado |
| :--- | :--- |
| **Pérdida de conectividad** | Un fallo puntual se tolera (`TRANSIENT_FAILURE_WITHIN_TOLERANCE`). Al segundo fallo consecutivo pasa a `CONNECTED_NO_INTERNET`, detiene el cronómetro de sesión y programa espera con backoff exponencial si la automatización está activa. |
| **Cambio de SSID** | `WifiMonitor` actualiza el estado al instante; si el nuevo SSID no coincide exactamente o Android lo oculta (`<unknown ssid>`), transiciona a `WRONG_SSID`, reinicia el cronómetro y **bloquea cualquier intento de autenticación**. |
| **Cierre del proceso** | La memoria efímera (`DataSession`, cronómetro monotónico, estado de reintentos) se pierde. Al volver a abrir la app, `SessionTracker` marca el estado como `UNKNOWN_AFTER_RESTART` ("Desconocido tras reinicio") hasta comprobar conectividad/portal en vivo; nunca confía en contadores persistidos. |
| **Reinicio del dispositivo** | No se inicia un servicio en segundo plano automáticamente al arrancar (`BOOT_COMPLETED` evitado por restricciones de Android 14/15 sobre servicios `dataSync`). Las preferencias y credenciales cifradas permanecen disponibles de forma segura para cuando el usuario inicie la supervisión. |

### Restricciones de Android respetadas
1. **Límites de ejecución en segundo plano:** En Android 14+ y 15+, el sistema aplica cuotas de tiempo a servicios `dataSync` (`onTimeout`) y restricciones de ahorro de energía (Doze). Cuando ocurre `onTimeout`, el servicio pausa la automatización de forma limpia y lo registra en Diagnóstico.
2. **Lectura de SSID:** Android 8.1+ y 10+ requieren `ACCESS_FINE_LOCATION` y Servicios de ubicación activos para leer el SSID conectado. Si faltan, la app informa el motivo exacto y bloquea la autenticación por seguridad.
3. **Notificaciones:** Android 13+ exige `POST_NOTIFICATIONS` para mostrar la notificación en curso y las alertas de sesión.

---

## 3. Plan de pruebas manuales en dispositivo físico (`WIFI_ETECSA` / `nauta_Hogar`)

1. **Configuración inicial y almacenamiento seguro:**
   - Ir a **Config**, fijar SSID objetivo (`WIFI_ETECSA` o `nauta_Hogar...`), guardar credenciales NAUTA y verificar que quedan enmascaradas y bloqueadas bajo **Cambiar credenciales**.
   - Ajustar intervalo (p. ej. `60s`) y activar reconexión automática.
2. **Bloqueo por SSID distinto o desconocido:**
   - Conectarse a otra red Wi-Fi distinta al objetivo y pulsar **Iniciar** en **Panel**.
   - Verificar estado `WRONG_SSID` y ausencia total de peticiones de login en **Diagnóstico**.
3. **Autenticación automática ante portal cautivo:**
   - Conectarse al SSID objetivo sin sesión activa y pulsar **Iniciar**.
   - Observar transición `CHECKING_CONNECTIVITY -> AUTHENTICATING -> CONNECTED`, inicio del reloj transcurrido (`HH:MM:SS`) y ausencia de secretos en **Diagnóstico**.
4. **Pausa y reanudación:**
   - Pulsar **Pausar** y comprobar que la automatización se suspende; luego **Reanudar** y **Detener**.
5. **Credenciales inválidas / respuesta ambigua:**
   - Probar temporalmente una contraseña incorrecta y comprobar transición a `ERROR` recuperable con explicación clara sin bucle infinito de reintentos.
6. **Cierre del proceso:**
   - Cerrar completamente la app desde recientes, reabrirla y comprobar que el estado tras reinicio exige nueva comprobación antes de mostrar sesión activa.
