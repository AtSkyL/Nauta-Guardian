# Nauta Guardian --- Fase 2: Aplicación Android funcional

## Objetivo

Convertir la prueba técnica validada en una aplicación Android
utilizable: configuración de la red y credenciales, monitorización
controlada, autenticación automática y visualización del estado de
sesión.

La Fase 2 depende de que la Fase 1 haya confirmado el flujo de
autenticación y las comprobaciones posibles del estado NAUTA.

## Stack

-   Kotlin.
-   Jetpack Compose para interfaz.
-   Ktor Client para HTTP.
-   Coroutines y Flow para operaciones asíncronas y estado observable.
-   DataStore para preferencias no secretas.
-   Android Keystore para proteger material sensible; elegir una
    solución de almacenamiento de credenciales compatible y documentada.
-   Android `ConnectivityManager` para cambios de conectividad.

Mantener las dependencias al mínimo. No introducir una arquitectura
compleja ni librerías de inyección de dependencias salvo que el proyecto
lo justifique.

## Arquitectura mínima

Separar responsabilidades sin sobrediseñar:

-   `NautaClient`: protocolo HTTP de NAUTA, cookies y autenticación.
-   `WifiMonitor`: estado Wi-Fi y SSID.
-   `ConnectivityChecker`: prueba de acceso real a Internet y detección
    de portal.
-   `ConnectionCoordinator`: máquina de estados y coordinación.
-   `SessionTracker`: tiempo transcurrido y datos de sesión confirmados.
-   `SettingsStore`: SSID, preferencias y configuración.
-   `CredentialStore`: almacenamiento seguro de credenciales.
-   UI Compose: panel, configuración y mensajes de error.

La lógica de protocolo debe depender lo menos posible de Android para
facilitar su extracción futura a un módulo compartido.

## Máquina de estados

Modelar estados explícitos, por ejemplo:

-   `WIFI_DISCONNECTED`
-   `WRONG_SSID`
-   `CHECKING_CONNECTIVITY`
-   `CONNECTED_NO_INTERNET`
-   `CAPTIVE_PORTAL_DETECTED`
-   `AUTHENTICATING`
-   `CONNECTED`
-   `SESSION_EXPIRED`
-   `RETRY_WAIT`
-   `ERROR`

Definir transiciones válidas y evitar que varios eventos simultáneos
inicien autenticaciones duplicadas.

## Funcionalidades

### 1. Configuración inicial

Permitir configurar:

-   SSID objetivo.
-   Usuario NAUTA.
-   Contraseña NAUTA.
-   Activación o desactivación de reconexión automática.
-   Intervalo de comprobación, dentro de límites razonables.
-   Preferencias de notificación.

No incluir credenciales reales en recursos, código fuente, logs,
analytics ni archivos de configuración versionados.

### 2. Monitorización

-   Escuchar cambios de conectividad con las API oficiales de Android.
-   Comprobar el SSID cuando el sistema permita conocerlo.
-   No iniciar autenticación si el SSID no coincide exactamente con el
    objetivo.
-   Comprobar Internet con timeouts y más de un destino cuando sea
    apropiado.
-   Aplicar tolerancia a fallos puntuales antes de declarar una caída.
-   Evitar sondeos agresivos que consuman batería o generen tráfico
    excesivo.

### 3. Autenticación y recuperación

-   Invocar `NautaClient` solo cuando el estado indique que es
    necesario.
-   Evitar intentos simultáneos.
-   Aplicar backoff exponencial con límite y un tiempo mínimo entre
    intentos.
-   Permitir cancelar o pausar la automatización.
-   Volver a comprobar Internet después de autenticarse.
-   Si la respuesta es ambigua, no repetir el login indefinidamente:
    pasar a un estado de error recuperable y explicar el motivo.

### 4. Tiempo de sesión

Mostrar por separado:

-   Tiempo transcurrido desde que la app confirmó conectividad
    autenticada.
-   Tiempo restante, únicamente si el portal proporciona un dato fiable.
-   Si no existe un dato verificable, mostrar "No disponible" en lugar
    de inventar una duración.

Usar un reloj monotónico para medir intervalos durante la ejecución. Al
reiniciar el proceso, reconstruir el estado con datos del portal o
marcarlo como desconocido; no confiar ciegamente en un contador
persistido.

### 5. Interfaz

Pantallas mínimas:

-   Panel principal: SSID, estado, tiempo transcurrido, tiempo restante
    si existe y última comprobación.
-   Configuración: SSID, credenciales y opciones de monitorización.
-   Diagnóstico: eventos recientes y errores sin secretos.

La interfaz debe permitir iniciar, detener y pausar la automatización.

## Seguridad y privacidad

-   No registrar usuario, contraseña, cookies, tokens ni contenido
    sensible de respuestas.
-   No desactivar validación TLS ni aceptar certificados arbitrarios.
-   No exportar credenciales en texto plano.
-   Evitar recopilar datos que no sean necesarios.
-   Explicar qué permisos solicita Android y por qué.
-   Proteger el acceso a la configuración sensible cuando sea razonable.

## Entregables

1.  Aplicación Android instalable para pruebas internas.
2.  Código organizado por responsabilidades.
3.  Pantallas Compose funcionales.
4.  Configuración y almacenamiento seguro de credenciales.
5.  Máquina de estados y política de reintentos.
6.  Pruebas unitarias de transiciones, temporizadores y lógica de
    reintentos.
7.  Pruebas manuales documentadas en dispositivo real.

## Criterios de aceptación

-   La aplicación nunca intenta autenticarse en un SSID distinto al
    configurado.
-   Detecta y recupera una caída reproducible sin duplicar intentos.
-   El usuario puede pausar y reanudar la automatización.
-   Los errores de autenticación y conectividad se muestran claramente.
-   El tiempo transcurrido es coherente; el restante solo se muestra si
    está confirmado.
-   La app no expone secretos en logs.
-   El consumo de batería y tráfico es razonable en una prueba
    prolongada.
-   La pérdida de conectividad, cambio de SSID, cierre del proceso y
    reinicio del dispositivo tienen un comportamiento documentado.

## Instrucciones para el agente

Reutiliza el código validado en Fase 1. No cambies el protocolo NAUTA
sin evidencia y pruebas. Prioriza comportamiento correcto y observable
sobre animaciones o diseño visual elaborado. Mantén una única fuente de
verdad para el estado de conexión. No afirmes que la app puede
permanecer activa indefinidamente: respeta las restricciones de Android
y documenta las limitaciones.
