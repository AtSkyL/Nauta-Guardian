# Nauta Guardian --- Fase 1: Prueba técnica

## Objetivo

Demostrar, antes de construir la aplicación completa, que es posible
detectar el estado de conectividad y autenticar una sesión NAUTA
mediante HTTP nativo desde Android.

Esta fase debe terminar con una prueba técnica reproducible y
documentada. No debe convertirse todavía en una aplicación de
producción.

## Stack de esta fase

-   Kotlin.
-   Android Studio y Gradle con Kotlin DSL.
-   Ktor Client para HTTP.
-   Kotlin Coroutines.
-   Android `ConnectivityManager` y `WifiManager`/API Wi-Fi vigente,
    respetando las restricciones de permisos y versiones de Android.
-   Pruebas unitarias para la lógica independiente de Android.

Usar versiones estables y compatibles entre sí en el momento de
implementar. Registrar las versiones elegidas en el proyecto; no copiar
versiones antiguas de tutoriales.

## Alcance

### 1. Inspección del portal

Investigar el flujo real de `https://secure.etecsa.net:8443` desde un
dispositivo conectado a la red correspondiente.

-   Identificar redirecciones, cookies, campos del formulario, método
    HTTP, endpoint y parámetros requeridos.
-   Inspeccionar cómo se representa un inicio de sesión correcto y uno
    fallido.
-   Investigar cómo se consulta el estado de la sesión y si el portal
    expone tiempo restante o duración.
-   Comprobar el comportamiento TLS/certificado sin desactivar la
    validación TLS.
-   Registrar qué datos parecen depender de la conexión actual (por
    ejemplo, IP, MAC, tokens o cookies).

No asumir que un endpoint, parámetro o respuesta descritos por proyectos
de terceros siguen vigentes. Verificarlos contra el portal actual.

### 2. Detección de red

Implementar una utilidad que pueda:

-   Detectar si el dispositivo está conectado a una red Wi-Fi.
-   Obtener el SSID cuando Android permita acceder a él.
-   Comparar el SSID con el configurado, normalizando comillas y valores
    desconocidos sin aceptar otra red por error.
-   Detectar cambios de red y pérdida de conectividad.
-   Diferenciar conectividad de red local de acceso real a Internet.

Documentar los permisos y restricciones de Android por versión. No
solicitar permisos innecesarios ni intentar eludir restricciones del
sistema.

### 3. Comprobación de Internet

Crear un comprobador que no dependa de un único servidor:

-   Usar endpoints de comprobación de conectividad adecuados y
    configurables.
-   Aplicar timeouts breves.
-   Reintentar de forma limitada.
-   Distinguir, hasta donde sea posible, entre Internet disponible, sin
    Internet, portal cautivo y resultado inconcluso.
-   No declarar que el portal está activo únicamente porque una petición
    devuelve HTTP 200.

### 4. Cliente NAUTA experimental

Implementar un cliente HTTP aislado que:

-   Mantenga cookies y estado de sesión cuando sea necesario.
-   Reproduzca el flujo de autenticación observado.
-   No registre contraseñas, cookies ni tokens.
-   No desactive la validación TLS.
-   Devuelva resultados tipados: autenticación correcta, credenciales
    rechazadas, sesión ya activa, respuesta inesperada, error de red y
    error TLS.
-   Verifique el resultado mediante una comprobación posterior, no solo
    por el código HTTP.

Las credenciales de prueba no deben quedar hardcodeadas ni subirse al
repositorio.

### 5. Consulta de sesión

Investigar si NAUTA ofrece una forma fiable de consultar:

-   Estado de sesión.
-   Hora de inicio o tiempo consumido.
-   Duración o tiempo restante.

Si el portal no proporciona tiempo restante de forma verificable,
documentarlo explícitamente. No inferir una duración fija ni mostrar una
estimación como dato confirmado.

## Fuera de alcance

-   Interfaz completa.
-   Servicio permanente en segundo plano.
-   Reconexión automática continua.
-   Historial y estadísticas.
-   Compatibilidad con Windows o Linux.
-   Publicación en tiendas.
-   Arquitectura multiplataforma.

## Entregables

1.  Proyecto Android mínimo que compile.
2.  `NetworkInspector` o equivalente para inspeccionar
    Wi-Fi/conectividad.
3.  `NautaClient` experimental separado de la lógica Android.
4.  Informe del flujo HTTP observado, sin secretos.
5.  Matriz de resultados de pruebas: éxito, credenciales erróneas,
    sesión activa, portal inaccesible, TLS fallido y pérdida de red.
6.  Lista de limitaciones conocidas y decisión sobre la viabilidad de
    consultar el tiempo restante.

## Criterios de aceptación

-   La app identifica correctamente el SSID esperado y rechaza otro
    SSID.
-   Puede distinguir Wi-Fi conectada de Internet funcional en las
    pruebas realizadas.
-   La autenticación HTTP funciona en una prueba real autorizada o queda
    documentado con precisión el bloqueo técnico.
-   Una respuesta HTTP 200 no se considera por sí sola prueba de
    autenticación correcta.
-   Los errores se clasifican y no provocan reintentos infinitos.
-   No se filtran credenciales, cookies ni tokens en logs.
-   TLS permanece validado.
-   Las instrucciones para reproducir las pruebas están documentadas.

## Instrucciones para el agente

Trabaja de forma incremental. Antes de implementar el protocolo,
inspecciona el portal y documenta el flujo observado. No inventes
endpoints, parámetros ni formatos de respuesta. Si una parte no puede
verificarse, márcala como pendiente y explica qué evidencia falta. No
avances a la Fase 2 hasta cumplir los criterios de aceptación o entregar
un informe claro de bloqueo.
