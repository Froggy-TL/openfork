# OpenFork Mobile (APK)

App Android que une dos cosas:

- **Chat**: la interfaz web de OpenFork (el server de Termux) con diseño de escritorio.
  Botones `A−` / `A+` cambian el ancho de diseño; `⚙` cambia la URL del server.
- **Navegador**: un navegador con sesiones persistentes (cookies, localStorage) que el
  agente de OpenFork controla mediante el protocolo de navegador del server (host v3).
  Tú también puedes usarlo: inicia sesión en una cuenta y el agente la reutiliza.

El punto verde/rojo indica si el host está registrado en el server.

## Uso

1. Arranca el server en Termux (puerto 4097 por defecto).
2. Abre la app. Pide permiso de notificaciones (el servicio mantiene vivo el host).
3. Pestaña **Navegador**: navega o inicia sesión. Pide al agente que use el navegador.

## Límites del MVP

- Click, escribir, desplazar y capturar usan toques nativos solo con la app abierta; en segundo
  plano caen a eventos DOM y la captura de pantalla no está disponible.
- Sin grabación, DevTools, extensiones, WebMCP ni visual diff (devuelven "no soportado").
- Google bloquea inicios de sesión en WebViews en algunos casos.
