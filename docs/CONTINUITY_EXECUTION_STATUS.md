# TVPlayAir — Estado vivo de continuidad

Última actualización: 2026-12-24. Rama de trabajo: `feat/direct-airplay-playback`.

> Este documento es la **fuente operativa de verdad** para decidir el siguiente cambio. Separar siempre **observado en código**, **implementado**, **probado** y **pendiente**. Nunca convertir una hipótesis de rendimiento en una promesa.

## Norte de producto

Recepción AirPlay en Android TV con presentación automática y minimalista: música con carátula y controles; vídeo directo inmersivo; sin duplicación de pantalla, desactivada desde el 2026-12-24. Al cambiar de canción, app o modalidad, conservar la sesión de recepción y mostrar **solo** el medio actual, sin carátulas ni fotogramas antiguos. Buscar transiciones rápidas, pero medir antes de declarar latencia mínima. No implica implementar CarPlay ni controlar el ciclo de vida de las apps iOS.

## Decisiones que mantenemos

1. **Receptor desacoplado de la UI**: `SessionService` corre en `:session`; la Activity no es autoridad del protocolo. El video directo conserva el reproductor durante cambios de configuración. Falta verificar la continuidad al cerrar la pantalla.
2. **Reutilización condicionada**: conservar Media3 ExoPlayer entre vídeos y limpiar media items; no mantener varios decodificadores 4K sin medición de memoria y capacidades.
3. **Una autoridad de reproducción**: reutilizar `AirPlayPlaybackEvents` y su `playbackId`; extender el control de identidad a Binder, UI, comandos y metadatos. Evitar un segundo árbitro contradictorio.
4. **Separar datos de transporte**: `onNowPlaying(null)` no equivale a `onAudioStreamStopped`. Solo señales de transporte pueden detener RAOP.
5. **Calidad adaptativa**: permitir selección adaptativa de pistas en Media3, sin forzar bitrate máximo.
6. **Primera imagen válida**: no declarar transición visual completa hasta recibir primer fotograma del medio actual; disponer de timeout y estado recuperable.

## Evidencia y estado

| Aspecto | Evidencia de código | Estado |
|---|---|---|
| Sesiones vídeo | `AirPlayPlaybackEvents.SessionKey(peer, appleSessionId)` y `playbackId`; control de sesión en `/play`, `/stop`, `/rate`, `/scrub` | Identidad propagada por Binder para el video directo |
| RAOP y metadatos | `MainActivity.onNowPlaying` y `SessionService.onNowPlaying` no deben detener el audio por metadata nula | Implementado; transiciones de audio por validar en TV |
| Motor Media3 | `WebVideoPlayer.stopAndClear` conserva instancia y limpia media items | Implementado; coste y frames residuales sin medir |
| ABR | Se quitó `setForceHighestSupportedBitrate(true)` | Implementado; buffering sin medir |
| Órdenes de vídeo | `MainActivity` filtra comandos si no hay reproducción directa activa | Implementado; las órdenes llevan playbackId hasta la Activity |
| Callbacks Binder | Callback y ServiceConnection por epoch; eventos despachados solo si el vínculo sigue vigente | Implementado (`324716c7`); compila en CI; faltan pruebas instrumentadas de reconexión |
| Vida de motores | DirectVideoViewModel conserva ExoPlayer y MediaSession durante cambios de configuración. Se verifica el Binder y el ID del medio al volver a conectar la superficie | Implementado en e3357d6; falta verificar la recreación en Android TV |
| Primer fotograma de video directo | Media3 identifica el medio y la superficie del evento. El coordinador solo revela la reproducción vigente y restaura la ruta anterior si supera 15 s | Regresiones JVM ejecutadas. Composición y latencia física pendientes |
| Interoperabilidad real iOS | Depende de protocolos y política de cada app, DRM y estado de iOS | No certificada |

## Ruta de ejecución — en este orden

### A. Integridad de sesión (bloqueante)

- [ ] Inspeccionar eventos RTSP/RAOP y HTTP y definir qué identificadores son realmente confiables. La IP sola no basta.
- [x] Añadir cierre terminal y epoch en `SessionConnection` para impedir reconexión tras `close()` y notificaciones `onSharedMemoryReady` encoladas de epochs anteriores (commit `5128f525`).
- [x] Aislar callbacks Binder y ServiceConnection por epoch de vínculo; descartar entregas de vínculos anteriores (`324716c7`).
- [ ] Incorporar pruebas JVM/Robolectric para callbacks encolados y reconexión; comprobar compilación y CI.
- [x] Vincular órdenes directas a `playbackId` y descartar `stop/seek/rate` obsoletos antes de tocar la UI.
- [ ] Definir señales explícitas de inicio/parada de audio y limpiar estado solo cuando corresponda.

### B. Continuidad audiovisual

- [x] Conservar referencia del vídeo directo activo en `SessionService` y reenviarla al registrar una Activity nueva (`7becbe52`); se vuelve a conectar la superficie si se conserva ExoPlayer y se prepara desde el punto guardado si se perdió.
- [x] Restaurar posición exacta en VOD y pausa explícita del mando o del iPhone al registrar otra Activity. El servicio invalida el video al terminar y rechaza actualizaciones de una Activity reemplazada.
- [ ] Verificar en Android la recreación de Activity, la desaparición temporal de superficie y el comportamiento del servicio en segundo plano.
- [x] Confirmar el primer fotograma del video directo vigente y acotar la preparación a 15 s. La verificación visual del cambio corresponde a la prueba de integración en TV.
- [x] Impedir que `prepareAndPlay` reactive vídeo tras `stop` durante `SWITCHING_TO_DIRECT` (`31b6b4c2`, `793d6e31`); añadida prueba de regresión (`94c7de7b`). Ejecución pendiente.
- [ ] Verificar recuperación audio→vídeo→audio y espejo→vídeo→espejo, sin audio doble ni estado stale.
- [ ] Controlar metadatos y carátulas con identidad del medio; cancelar resultados asíncronos obsoletos.

### C. Rendimiento y certificación

- [x] Verificar compilación Android y pruebas JVM y nativas en la [CI de e3357d6](https://github.com/ReinierTutoriales/TVPlayAir/actions/runs/44937591482).
- [ ] Ejecutar lint independiente.
- [x] Añadidas pruebas JVM de 100 transiciones y telemetría obsoleta en `AirPlayPlaybackEventsTest` (`1ebe8039`); ejecución pendiente.
- [ ] Pruebas de reconexión/cierre Binder, eventos reordenados, superficies y errores.
- [ ] Instrumentar primer frame, primera muestra de audio, buffering, dropped frames y p50/p95/p99.
- [ ] Documentar por separado pruebas simuladas y compatibilidad real iPhone/Android TV.

## Regla para incorporar nuevas ideas

Registrar: **hipótesis → evidencia oficial/código → alternativa más simple → coste y riesgo → prueba de aceptación → decisión**. Si la prueba falla, revertir o revisar la idea; si pasa, actualizar esta tabla y la arquitectura. Mantener cambios concentrados en la misma rama, sin fusionar antes de CI verde.

## Documentos relacionados

- [Arquitectura y limitaciones](TVPLAYAIR_CONTINUITY_ARCHITECTURE_2026.md)
- [Especificación de ingeniería](ENGINEERING_SPEC_v1.0.md)

### Registro de ejecución — 2026-11-21

- `5128f525`: `SessionConnection.close()` se vuelve terminal; `connect()` y backoff no reconectan tras cierre; los avisos de memoria compartida encolados comprueban epoch. **No resuelve todavía callbacks generales de vínculos anteriores.** Compilación y pruebas CI aún sin verificar.

- `324716c7`: cada vinculación crea un callback Binder, DeathRecipient y ServiceConnection propios; todas las entregas comprueban epoch al ejecutarse. El mapeo de memoria se serializa en el hilo principal con detach para evitar carreras entre ambos. **No se ha validado todavía por CI**.

- `ab043231`: corrige propiedad de ParcelFileDescriptor antes de despacho asíncrono; cierra FDs si epoch inválido. Revisar manejo de error de mapeo nativo y verificar compilación.
- `1ebe8039`: cuatro pruebas unitarias del árbitro AirPlay, incluida secuencia de 100 cambios. Son pruebas de estado, **no** de latencia ni de interoperabilidad iOS. No ejecutadas en esta sesión.

- `793d6e31`: el coordinador comprueba el estado tras la preparación y no declara `DIRECT_ACTIVE` si una parada ya lo cambió. Prueba añadida; no hay workflow PR asociado a ese commit según consulta, por tanto no certificada.

- `7becbe52`: el servicio retiene `pendingDirectUrl` como referencia de vídeo activo, incluso con callback UI presente; la reenvía en `registerCallback`. Limitación: una recreación puede reiniciar la preparación desde la posición inicial y no preservar pausa/posición; debe resolverse antes de certificar continuidad.
- `db3d4167`: `MainActivity` acepta `stop` durante `SWITCHING_TO_DIRECT`; falta identidad `playbackId` en órdenes para descartar comandos obsoletos.

## Consolidación de identidad y restauración (2026-11-21)

- `a15fea5c`–`bcf736f4`: AIDL incorpora `finishDirectPlayback(playbackId)`; el servicio invalida exclusivamente la referencia del ID coincidente; Activity avisa en fin natural, stop y fallo de preparación. El servicio registra posición a partir de telemetría del mismo ID (`dfaf229c`).
- **Pendiente crítico**: el callback `onPlaybackFinished` del reproductor no incluye ID de origen; si llega tarde podría afectar una reproducción posterior. Los comandos AirPlay tampoco transportan ID de origen de extremo a extremo. La posición inicial AirPlay usa semántica mixta (fracción/segundos): validar checkpoint para valores ≤1 segundo. Falta restauración de pausa y propiedad persistente del motor.
- **Verificación**: commits publicados; compilación, pruebas de integración, CI y latencias no verificadas. No declarar terminado ni fusionar a main sin estas evidencias.

- `87721c18`: checkpoint solo con telemetría lista y posición >1 s; evita que estado inicial cero borre la posición AirPlay y evita ambigüedad fracción/segundos por debajo de 1 s. Pendiente modelar explícitamente unidad de posición.
- `5810fcff`: reenvío duplicado de la misma reproducción activa no reinicia Media3. Requiere prueba de registro de callback duplicado.

- `b4870978`–`058d7242` (2026-11-21): `/scrub`, `/rate`, `/stop` capturan `playbackId` desde `AirPlayPlaybackEvents.control` y lo propagan por `AirPlayProtocolListener`, `SessionService`, AIDL y `SessionConnection` hasta `MainActivity`. Servicio y Activity descartan comandos para un ID distinto del vigente. **Pendiente**: prueba compilada de todas las firmas AIDL, regresión de cambios rápidos, confirmación CI y sincronización de estado de pausa.

- `76a4a7fc`: servicio guarda `paused` por reproducción, actualiza con `/rate` y reenvía pausa al registrar Activity después de URL. Solo restaura pausas explícitas de protocolo; no es persistencia completa del reproductor ni elimina el reinicio del decodificador.
- `a62312e7`: prueba nueva de correlación de `playbackId` de controles tras transición. **Prueba añadida, no ejecutada**. Pendientes: compilación AIDL, pruebas CI, cambio de Activity y reproducción sin reinicio.

- `4132f315` (2026-11-21): añadidas pruebas de aislamiento de `stop` entre peers y de comandos para nueva reproducción del mismo peer.
- `e5534122`: se conserva la pausa explícita del protocolo; no se interpreta `Media3.isPlaying=false` durante transición READY como pausa del usuario. Checkpoint de posición solo si `isReady && !isBuffering` y posición >1 s. **Pendiente**: estado real `playWhenReady`, prueba de restauración, validación CI y arquitectura de reproductor persistente.


## Confirmación visual del video directo

La superficie de ExoPlayer permanece conectada bajo una capa negra mientras se prepara el siguiente video. `AnalyticsListener.onRenderedFirstFrame` comprueba el identificador del medio, la superficie y el instante de renderizado antes de revelar la imagen. Una fuente solo de audio recibida por esta ruta se confirma cuando Media3 está listo y selecciona una pista de audio. Si falla el arranque o transcurren 15 s, el receptor vuelve al espejo disponible o a espera, devuelve el control de audio y envía el estado `stopped` por el canal inverso para la reproducción afectada.

`direct_startup` en Logcat registra resultado, identificador y milisegundos desde la recepción de la orden en la Activity. Esa medida incluye el despacho del evento al hilo principal y no incluye la red desde el iPhone. Las pruebas JVM cubren 100 reemplazos consecutivos con fotogramas, finales y temporizadores atrasados, además de restauración tras un timeout. Falta medir percentiles y verificar la composición real del frame en Android TV.

Se conserva Media3 1.11.1 estable. La beta 1.12.0-beta01 mejora el uso de memoria de los segmentos del búfer y contiene ajustes de renderizado entre periodos, pero esta transición puede resolverse con la versión estable y una sola instancia del reproductor. [API del primer fotograma](https://developer.android.com/reference/androidx/media3/exoplayer/analytics/AnalyticsListener#onRenderedFirstFrame(androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,java.lang.Object,long)) · [Notas de Media3](https://developer.android.com/jetpack/androidx/releases/media3)


## Restauración de video al recrear la Activity

El proceso de sesión entrega el último punto de VOD en milisegundos y la intención de reproducción en una sola llamada Binder. El punto admite cero y posiciones inferiores a un segundo, independientemente de la fracción inicial de AirPlay. Se registra al avanzar en una línea de tiempo VOD navegable y al ocultar o destruir la pantalla. Si el video es en vivo, Media3 vuelve a elegir la posición inicial. El video preparado en pausa recibe esa intención antes de llamar a `prepare()`.

El mando y el iPhone actualizan una sola intención explícita bajo el mismo bloqueo. Una pausa por interrupción temporal de Media3 no modifica esa intención. El servicio compara el Binder de la Activity y el identificador de reproducción antes de aceptar cambios. Tras perder ExoPlayer, la restauración vuelve a preparar el medio. Si se conserva durante un cambio de configuración, solo se conecta la nueva superficie. [Contrato de Player en Media3](https://developer.android.com/reference/androidx/media3/common/Player)


## Reutilización del reproductor durante cambios de configuración

`DirectVideoViewModel` conserva el ExoPlayer y su MediaSession durante un cambio de configuración que recrea la Activity. La pantalla anterior suelta la superficie y sus callbacks. La nueva vuelve a conectar el mismo reproductor si coinciden el Binder del servicio y el identificador de la reproducción vigente. En este caso no se vuelve a cargar ni preparar el medio. El punto de restauración se mantiene para cuando Android pierde el reproductor. El espejo se queda como ruta de retorno durante la restauración del video directo, sin arrancar un segundo decodificador.

**Evidencia de e3357d6.** Pasaron 59 pruebas JVM locales y la [CI del commit](https://github.com/ReinierTutoriales/TVPlayAir/actions/runs/44937591482). Las pruebas cubren el retorno al espejo sin iniciarlo durante la restauración. Falta verificar en Android TV el cambio de superficie con video en marcha y en pausa, y una parada recibida entre las dos pantallas. El lint local quedó pendiente por la descarga de Gradle.

Este alcance cubre recreaciones conservadas por ViewModel. La extensión del selector nativo de iOS sigue pendiente. El video directo AirPlay tiene un traspaso al servicio de reproducción cuando Android destruye la Activity. La extensión requiere verificar la ruta en iOS 27 con un destino Android real. [ViewModel de Android](https://developer.android.com/topic/libraries/architecture/viewmodel) · [Rutas de medios de Apple](https://developer.apple.com/documentation/avsystemrouting/routing-and-streaming-media-to-remote-devices)


## Continuidad de AirPlay fuera de la pantalla

Para video directo AirPlay, la app registra la misma MediaSession en un MediaSessionService mientras la pantalla está visible. Si Android destruye la Activity, el servicio conserva ExoPlayer y la conexión de control AirPlay, sin retener la superficie ni los callbacks de la pantalla anterior. El iPhone sigue pudiendo pausar, reanudar, buscar y detener. El servicio libera el reproductor si llega otra fuente, cae la conexión o termina el video. Si la pantalla vuelve antes, toma el reproductor existente y solicita el estado vigente al servicio AirPlay.

El traspaso conserva las reglas de segundo plano de Android y cubre la reproducción directa que tenga su sesión de medios registrada. Espejo y RAOP mantienen sus ciclos de vida existentes. Falta comprobar la destrucción y reapertura de la Activity en Android TV, con el video en marcha y en pausa. [Reproducción en segundo plano con MediaSessionService](https://developer.android.com/media/media3/session/background-playback)

### Congelaciones de vídeo directo y duplicación

- El Run #177 aprobó Android CI en `533b604`. Ese cambio evita reutilizar una respuesta FCUP con coincidencia al atender otra petición. El log de #176 mostró cruces entre manifiestos de audio y vídeo. Un primer fotograma del espejo confirma el arranque, pero no la continuidad.
- El proxy vincula cada URL interna a la reproducción activa, comparte peticiones simultáneas de la misma URL y vuelve a consultar al emisor en la siguiente recarga HLS. Solo acepta respuestas con coincidencia de ID o URL. Si la respuesta trae ambos, deben coincidir. Los timeouts y reemplazos invalidan las peticiones pendientes.
- El espejo mantiene la espera de fotograma clave hasta que MediaCodec acepta el búfer. Si el decodificador no acepta entrada, vuelve a crearlo con SPS/PPS/VPS antes de continuar desde un nuevo fotograma clave.
- Verificación física pendiente. En el Android TV, comprobar por separado cinco cambios de vídeo de YouTube por AirPlay, continuidad al bloquear el iPhone con reproducción directa activa y movimiento continuo en duplicación al alternar orientación y apps. Ante una pausa, conservar el log desde el primer fotograma hasta la congelación y la versión exacta del APK.
- Con `bef0e0e`, una prueba TCP en loopback reprodujo la pérdida de solicitudes FCUP: dos GET de pistas distintas llegaron antes de `/reverse`, el servidor registró `sent=false` y el canal abierto después nunca recibió las solicitudes.
- La misma prueba pasó con el cambio. El receptor espera al canal de la reproducción actual dentro de un único plazo de cuatro segundos. Comprobó respuestas de audio y vídeo en orden inverso, descarte de una respuesta duplicada y recarga con contenido nuevo. Esta prueba simula el emisor y ejerce el servidor HTTP real. La reproducción en Android TV sigue pendiente.

### Auditoría de audio del Run #179

- La captura de `d5de9bc` registró vídeo directo reproduciendo y un primer fotograma de espejo. Los 51 705 frames RAOP del tramo ALAC eran frames contabilizados al escribir en memoria compartida. Ese contador mezclaba fallos de selección de clave, errores de decodificación y rechazos del anillo.
- Un paquete inicial sin cabecera ALAC válida podía cerrar la selección de clave con `idx=-1` o aceptar una cabecera de otro códec. ALAC mantiene la selección pendiente hasta observar una cabecera compatible. El log distingue paquetes ALAC sin coincidencia, fallos del decodificador y frames PCM producidos, encolados y rechazados.
- La prueba JVM cifra un paquete inicial con cabecera de AAC y después una cabecera ALAC con la clave alternativa. Comprueba que el primero deja la selección abierta y que el segundo selecciona la clave correcta. Falta contrastar estos contadores con una sesión real y medir el desfase en un clip con destello y pulso de audio sincronizados. Los contadores globales de AudioFlinger y las correcciones de timestamp por sí solos no cuantifican ese desfase.

## Run #182 — Safari, HLS y retorno a RAOP

Base de la captura: `5599b25`. Esta revisión se apoya en los extractos de ADB compartidos. Los archivos completos permanecen en el equipo donde se capturaron.

| Evento observado | Tratamiento en TVPlayAir |
|---|---|
| Safari bloqueado: `/rate=0` → `playlistRemove` → `/stop` | Respetar el cierre explícito del video AirPlay. Si el emisor activa RAOP después, tratarlo como audio entrante. Evitar presentar la carátula o declarar audio activo únicamente porque Oboe volvió a abrirse. |
| HLS se detuvo tras un `504` del proxy al cargar la variante `itag/270` | La política de carga de Media3 1.11.1 ahora puede excluir temporalmente un manifiesto FCUP con `504` y elegir una variante elegible. Con una sola variante se conserva el reintento predeterminado. El cambio se limita a los manifiestos del proxy local. |
| SETUP + FLUSH sobre RTSP reutilizado: 5.179 paquetes ALAC sin coincidencia y cero PCM | El servidor comparte el estado de emparejamiento, la clave FairPlay y el IV. Este alcance es un candidato al fallo. Aislar el contexto de negociación por sesión y vincular la configuración del decodificador a la generación del flujo requiere reproducir la reutilización, incluidos los paquetes en tránsito. La prueba debe verificar el primer PCM de la generación nueva y una salida acotada cuando falla. |
| Realtek rechaza MMAP y luego abre Oboe en modo compartido | El tramo con `pcmProduced=0` se produce antes de la salida de audio. Evaluar el HAL y el sincronismo HDMI por separado con PCM válido. |

La configuración pública de Apple para reproducir con el iPhone bloqueado se aplica a la app iOS que posee la sesión de audio. Para fuentes compatibles que deban seguir sin Safari, la ruta de producto es un envío explícito que transfiera al TV un medio reproducible de forma autónoma. Debe quedar separado de AirPlay convencional, que respeta el `/stop` del emisor.

Fuentes: [Apple AVFoundation](https://developer.apple.com/documentation/avfoundation/configuring-your-app-for-media-playback) · [Interrupciones de audio en iOS](https://developer.apple.com/documentation/avfaudio/handling-audio-interruptions) · [Política de carga de Media3](https://developer.android.com/reference/androidx/media3/exoplayer/upstream/LoadErrorHandlingPolicy) · [Implementación de Media3 1.11.1](https://github.com/androidx/media/blob/1.11.1/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/upstream/DefaultLoadErrorHandlingPolicy.java).

Validación en TV pendiente: Safari con y sin una app de música previa, `/stop` explícito del usuario, cambio ABR con un manifiesto fallido y retorno a ALAC sobre la misma conexión RTSP. Correlacionar el primer PCM válido, el primer frame y la identidad de la carátula con la generación activa.

## Run #185 — diagnóstico en onn. 4K

Captura de `483aeb5` entre 21:46:53 y 21:48:55. Los manifiestos HLS mostrados respondieron `200` y el último vídeo seguía activo al terminar el extracto. Esto verifica reproducción en ese tramo. No se reprodujo el `504` ni aparecen muestras de PCM que permitan dar por cerrado el silencio ALAC del Run #182.

- Dos sockets locales expiraron unos 30 segundos después de servir sus manifiestos. El lector HTTP cierra el keep-alive FCUP sin registro de fallo si todavía no ha llegado ningún byte de la siguiente petición. Los timeouts de cabeceras parciales, del canal inverso y de la entrega del manifiesto conservan su tratamiento.
- El diagnóstico HTTP conserva tamaños, identificador FCUP y estados. Omite las URL firmadas, las consultas completas y el contenido de los manifiestos o plists.
- El primer frame de duplicación llegó 327 ms después de configurar el decoder. `lowLatency=false` y los avisos de fences no miden el desfase audiovisual. Los 97,47 ms corresponden a la estadística de escritura de AudioFlinger en HDMI, y los contadores acumulados requieren una captura antes/después para atribuir incrementos a TVPlayAir. Tampoco se puede cuantificar el desfase con esos datos. Medirlo requiere un estímulo audiovisual común y comparar su salida física de imagen y audio.

### Cambios de app y formato sobre conexiones reutilizadas

El Run #185 registra aperturas y negociaciones de control distintas durante cambios sucesivos de plataforma. Esto no implica que el usuario reprodujera dos fuentes simultáneamente. Antes, una negociación posterior podía sobrescribir el estado de la previa porque Pair Verify, FairPlay, la clave de audio y el IV eran globales. Ahora se conservan por conexión, incluso cuando cambia el protocolo del mismo socket. Sigue compartida la identidad pública del receptor.

Un nuevo `SETUP` de audio abre una generación y limpia la carátula y el reloj de metadatos aunque reutilice la misma conexión. `RECORD` mantiene la generación existente. Cubren estos casos las pruebas de Pair Verify intercalado, el reinicio aislado de FairPlay y el nuevo `SETUP` sobre la misma conexión. La validación en el TV debe comprobar audio válido y carátula vigente al alternar app de música, vídeo web, vídeo HLS y duplicación.

### Run #190 — Siguiente desde la pantalla de bloqueo

En `d84a8b6`, después de un `/stop`, el iPhone confirmó un evento inverso con `EVENT/1.0 200 OK`. El receptor aceptaba únicamente las variantes HTTP y RTSP y cerraba el canal ante esta respuesta. Ahora acepta la confirmación observada y sigue rechazando estados distintos de 200 o protocolos desconocidos.

El mismo registro muestra `/stop` seguido de un `/play` a los 598 y 712 ms. TVPlayAir reabría Oboe en ese intervalo y lo cerraba antes de preparar el siguiente vídeo. Para un `/stop` del emisor que retorna a reposo, el receptor aplaza hasta 850 ms la reapertura del audio previo. Un vídeo nuevo cancela la reapertura y un inicio RAOP notificado la adelanta. La duplicación y el fin natural del vídeo mantienen su transición habitual.

La parada del emisor se respeta. En el tramo final de la captura no se observa una orden posterior de reproducción, y los avisos del HAL no demuestran un fallo del canal de control.

## Auditoría 2026-12-24: solo vídeo directo y música

Decisión de producto: dejar de ofrecer la duplicación de pantalla sin borrar su código. Se retiran los bits 7 (Screen), 8 (ScreenRotate) y 42 (códecs de espejo) de mDNS, `/info` y `/server-info`. El puerto 7100 no se abre y un `SETUP` de tipo 110 se rechaza.

Todo lo siguiente está **implementado**. La validación en el TV está **pendiente**: puertas 10 a 14 de [HARDWARE_VALIDATION_v1.0.md](HARDWARE_VALIDATION_v1.0.md).

| Fallo encontrado en el código | Corrección | Prueba automática |
|---|---|---|
| `/play` ignoraba `Start-Position-Seconds` y el vídeo empezaba en 0 | Se lee como segundos absolutos | JVM |
| `playlistRemove` podía iniciar el elemento retirado | Se confirma sin reproducir | JVM (detección) |
| El volumen del iPhone solo se registraba | Se aplica al PCM y se restablece con cada emisor | JVM (ganancia) |
| Una excepción del decodificador AAC cerraba `:session` o dejaba silencio permanente | Se captura y se sustituye el decodificador, con reintentos limitados | No |
| Una petición mal formada podía cerrar `:session` | Se registra y se cierra solo esa conexión | No |
| El control se cerraba tras 30 s sin peticiones aunque siguiera la música o el vídeo | Se conserva mientras el medio de ese emisor sigue activo | JVM (parcial) |
| `ANNOUNCE` con Apple Lossless se trataba como PCM y no se leía su clave | Se leen códec, tramas, clave FairPlay e IV; se rechazan claves RSA | JVM (SDP) |
| mDNS no anunciaba ALAC (`cn=1`) | `cn=0,1,2,3` | JVM |
| El servicio de audio podía detenerse antes de `startForeground()` | Se promociona siempre primero | No |
| Al silenciar por foco de audio, el PCM antiguo quedaba en cola | Se descarta mientras está en silencio | Nativa |
| Si fallaba la reapertura de Oboe tras un cambio de ruta, no había otro intento | Comprobación cada 2 s mientras hay audio activo | No |
| Cualquier error de Media3 terminaba el vídeo | Recuperación limitada de red, directo atrasado y HLS sin extensión | JVM (decisión) |
| Un fallo al resolver DACP dejaba sin controles | Hasta 4 intentos y preferencia por IPv4 | JVM (dirección) |

Referencias: [errores de Media3](https://developer.android.com/media/media3/exoplayer/troubleshooting) · [ventana de directo](https://developer.android.com/media/media3/exoplayer/live-streaming) · [servicios en primer plano](https://developer.android.com/develop/background-work/services/fgs/launch) · [estados de MediaCodec](https://developer.android.com/reference/android/media/MediaCodec).

No está verificado si iOS sigue mostrando el TV como destino de vídeo sin el bit Screen. Si desaparece, revertir solo ese cambio.

## Auditoría de interfaz y ciclo de vida, 2026-12-24

**Implementado**, con validación en el TV **pendiente** (puertas 15 a 18).

| Fallo encontrado | Corrección |
|---|---|
| Al salir con música y terminar esta en segundo plano, el servicio cerraba la conexión. Al volver, la app quedaba sin recibir nada | Se abre una conexión nueva al volver |
| Un cambio de HDR, resolución, tema o mando recreaba la pantalla durante la reproducción | `MainActivity` gestiona esos cambios sin recrearse |
| La música que empezaba con la app en segundo plano no tenía servicio en primer plano | Se transfiere al servicio de audio |
| Ajustes y espera pedían el foco antes de crear el botón | El foco se pide junto al elemento |
| Mantener izquierda o derecha enviaba un salto por cada repetición | Los pasos se suman y se envía un solo salto |
| El vídeo se cancelaba a los 15 s, menos que su propio tiempo de lectura con reintentos | 30 s, con indicador de carga y aviso si falla |
| Avance y retroceso rápido no terminaban al soltar la tecla, y las teclas mantenidas repetían órdenes al iPhone | Se envía `playresume` al soltar y una sola orden por pulsación |
| La telemetría hacía llamadas síncronas desde el hilo de interfaz | Binder `oneway` |
| El APK de CI ejecutaba el audio nativo sin optimizar y en modo depurable | Compilación nativa `RelWithDebInfo` y APK no depurable salvo `-PtvplayairDebuggable` |

La interfaz usa componentes de TV Material 3: panel lateral de ajustes con `ListItem` y `Switch`, iconos [Material Symbols](https://github.com/google/material-design-icons) (Apache 2.0), márgenes de 5 % y botones de ±10 s. Referencias: [diseño para TV](https://developer.android.com/design/ui/tv/guides/styles/layouts) · [navegación](https://developer.android.com/training/tv/start/navigation).

Media3 1.12.0 corrige fallos de HLS al recargar segmentos y al buscar tras un cambio de calidad. Se usa la candidata rc02 hasta que se publique la estable.

## Cambios entre apps y bloqueo del iPhone, 2026-12-24

**Regla:** en el TV manda lo último que suena, sea cual sea la app o el navegador que lo envía. **Implementado**, con validación en el TV **pendiente** (puertas 19 a 22).

| Fallo encontrado | Corrección |
|---|---|
| La música de otra app no retiraba el vídeo, así que el TV seguía en la app anterior | El audio audible y sostenido (1,5 s) termina el vídeo y toma el TV |
| Al terminar un vídeo reaparecía la música anterior, porque su sesión RAOP seguía abierta | Un vídeo nuevo retira esa música. Solo vuelve si suena otra vez (0,8 s) |
| Una app en segundo plano podía recuperar el TV con `/action` | Solo un `/play` explícito cambia de app |
| Con la música en pausa y el iPhone bloqueado, el control se cerraba a los 30 s | La sesión dueña del audio no caduca por silencio |
| Entre dos vídeos, el control se cerraba a los 30 s aunque la app siguiera conectada | Se mantiene mientras siga abierto el canal inverso |
| Un evento sin confirmar en 5 s cerraba el canal inverso y dejaba a YouTube sin listas HLS | 30 s |
| Al cambiar de app dentro de la misma sesión de audio, el título nuevo se descartaba si su reloj RTP era menor, y seguía el anterior | `FLUSH` acepta un reloj nuevo; un elemento sin título borra el anterior |

Para detectar un iPhone que sale de la red se usa TCP keepalive (unos 3 minutos). Los umbrales de `AudioTakeover` son una estimación; ajustarlos con registros de `event=takeover` en el TV.

## Pantalla de música y carátulas, 2026-12-24

**Implementado**, con validación en el TV **pendiente** (puertas 23 y 24).

| Fallo encontrado | Corrección |
|---|---|
| La carátula se reducía a menos de 512 px y 192 KB, y el TV la ampliaba | Se conserva la que envía el iPhone; solo se reduce a partir de 2160 px o 2 MB |
| Las carátulas de más de 512 KB se descartaban al recibirlas | El límite sube a 4 MB |
| Si la carátula llegaba antes que el título, se descartaba | Se asocia a su canción al recibirla, no al terminar de decodificarla |
| Una carátula ilegible dejaba la anterior en pantalla | Se quita la anterior |
| Un elemento con nombres vacíos dejaba el título anterior | Sustituye al anterior |
| Varias carátulas seguidas podían llenar el búfer de Binder y perder la nueva | Viajan por `SharedMemory` |

La pantalla usa la carátula desenfocada como fondo y muestra portada, título, artista, progreso y controles. El progreso es el que envía el iPhone (`progress:`) y se detiene con `FLUSH`.

## Segundo plano y controles de música, 2026-12-25

La prueba de la v0.1.0 en el TV falló en dos puntos: el receptor desaparecía de AirPlay al minimizar la app y la pantalla de música no tenía anterior ni siguiente. **Implementado**, con validación en el TV **pendiente** (puertas 25 a 27).

La v0.1.0 **no** reproduce la desaparición en los emuladores de Android TV 12 y 14: tras 75 s minimizada, el puerto y el servicio en primer plano siguen activos. La causa en el TV real no está confirmada. Se corrigen los puntos del código que podían provocarla:

| Riesgo encontrado | Corrección |
|---|---|
| El bloqueo Wi-Fi de baja latencia solo actúa con la app en pantalla | Se añade el de alto rendimiento, que también actúa minimizada (hasta Android 13) |
| Si Android negaba el primer plano al reiniciar el servicio, el receptor se detenía para siempre | Sigue activo y lo reintenta |
| El anuncio mDNS y los puertos dejaban de reintentarse tras tres fallos | Reintentan cada 30 s; se anuncia de nuevo si el sistema retira el servicio o al encender la pantalla |
| Android podía congelar el proceso que reproduce con la app minimizada | El receptor se vincula a él mientras hay conexión |
| Con la app cerrada, la música conectaba pero nadie la reproducía | Un servicio la reproduce sin abrir la pantalla |
| Tras un cierre por memoria nada volvía a abrir el receptor | Un trabajo periódico lo inicia; desde Android 12 requiere la exención de batería, que la app solicita |

La app pide una vez, al abrirse, la exención de ahorro de batería y el acceso «Mostrar sobre otras apps». Con este último se abre sola al recibir vídeo o música, minimizada o cerrada. Sin él Android bloquea la apertura: la música suena sin pantalla y el vídeo requiere abrir la app.

Ajustes muestra el motivo del último cierre del receptor (Android 11 o posterior).

Anterior y siguiente dependían de que NSD encontrase el servicio DACP del iPhone. Si fallaba, los botones se ocultaban. Ahora se muestran siempre y el receptor pregunta además el puerto directamente al emisor (mDNS unidifusión), con reintentos. Si el emisor no ofrece control, la pantalla lo indica al pulsar.

`scripts/check_background_availability.sh` comprueba estos casos en un TV o emulador y se ejecuta en CI.

## Interfaz de TV, 2026-12-25

**Implementado**, comprobado en el emulador de Android TV 14 con `scripts/capture_screens.sh`; validación en el TV **pendiente**. Usa los componentes oficiales de Google para TV (`androidx.tv:tv-material` 1.1.0) y su cuadrícula de tres tarjetas.

| Pantalla | Cambio |
|---|---|
| Inicio | Nombre que se elige en el iPhone, estado, red e IP. Tres tarjetas: nombre, abrir al recibir y ajustes. Si falta el permiso para abrirse sola, el foco empieza en su tarjeta |
| Música | Carátula nítida sobre su versión desenfocada, tiempo restante y botón de pausa o reproducción según el estado real |
| Vídeo | Título solo si se conoce, tiempo restante y controles sin recuadro |
| Ajustes | Colores neutros y sección Estado con AirPlay, red y último cierre |

El fondo desenfocado se calcula por software, así que funciona desde Android 10, y su brillo se limita para que el texto blanco mantenga un contraste de al menos 4,5:1.

## Cambios entre apps, 2026-12-25

**Implementado** y comprobado en el emulador de Android TV 14 con un iPhone simulado (`scripts/check_app_switching.py`, se ejecuta en CI). Validación en el TV con un iPhone real **pendiente**.

| Fallo encontrado | Corrección |
|---|---|
| Con el móvil bloqueado durante un vídeo, el TV cerraba a los 30 s su conexión de control si otra app del móvil seguía consultando | Solo la app dueña del TV cuenta como conexión de control vigente |
| La música nueva tardaba 1,5 s de sonido en retirar un vídeo que la otra app no había detenido | 0,4 s si el emisor además describe la canción o su progreso; sin esa señal siguen siendo 1,5 s |

Cada app simulada tiene un color y un tono propios, y la prueba graba a la vez la imagen y el sonido del emulador. En las últimas cuatro pasadas, los 33 pasos terminaron con la imagen y el sonido de la última app elegida. Tiempos de una de las pasadas:

| Caso | Resultado medido |
|---|---|
| Cambio de música a música | Sonido en 0,2 s y carátula en 1,1 s |
| Cambio de vídeo sin detener a música | Sonido en 0,6 s y carátula en 1,1 s |
| Cambio a un vídeo | Entre 0,4 y 2 s |
| Móvil bloqueado 95 s con vídeo, con vídeo en pausa y con música en pausa | Sigue o se reanuda, sin volver a la app anterior |
| Parada o desconexión tardía de la app anterior | No afecta a la actual |
| Diez cambios seguidos, uno cada 1,5 s | Queda el último |
| App minimizada | Se abre sola: imagen en 2,1 s |

El iPhone simulado no reproduce el audio cifrado con FairPlay ni el comportamiento propio de iOS al bloquearse. Limitación conocida: si una app no envía título, carátula ni progreso tras `FLUSH`, la pantalla conserva los de la anterior.

## Continuidad entre contenidos y controles de vídeo, 2026-12-25

**Implementado** y comprobado con el iPhone simulado. Validación en el TV con un iPhone real **pendiente**.

| Fallo | Corrección |
|---|---|
| Al terminar o cambiar un contenido, aparecía el inicio de la app hasta que llegaba el siguiente | La última imagen o canción se queda hasta que llega lo siguiente, 8 s como máximo. Atrás, Detener en el TV y los errores salen al momento |
| Las funciones anterior y siguiente estaban bloqueadas durante el vídeo | Botones en pantalla y teclas del mando, también en audio por URL. La orden va al control remoto de la app que tiene el TV |
| El móvil no sabía que el vídeo había llegado a su final | Se envía la secuencia `loading`, `itemPlayedToEnd`, `stopped` (`ended`), `itemRemoved`, `currentItemChanged`, `stopped`, y `/playback-info` mantiene la posición final hasta el siguiente |
| Un vídeo en bucle no volvía a empezar, porque el móvil solo envía la posición inicial | El TV repite el último contenido si recibe una posición anterior al final |
| El vídeo esperaba 1,5 s de datos antes de empezar | Espera 0,7 s, y 2 s si se queda sin datos a mitad |

AirPlay no ofrece una orden propia de anterior o siguiente para vídeo: el TV la envía al control remoto (DACP) del móvil y la app emisora decide si la cumple. Un vídeo suelto de Safari, por ejemplo, no tiene siguiente.

## Controles, calidad y estabilidad, 2026-12-25

**Implementado** y comprobado en el emulador. Validación en el TV con un iPhone real **pendiente**.

| Aspecto | Antes | Ahora |
|---|---|---|
| Controles en pantalla | Vídeo con saltos de 10 s; botones de 48 y 60 dp | Solo anterior, pausa y siguiente, en audio y en vídeo; 56 y 72 dp |
| Pulsación antes de encontrar el control remoto del móvil | Se perdía | Espera hasta 4 s y se envía una vez |
| Conversión de 44,1 a 48 kHz | Interpolación cúbica: distorsión a 22 dB del tono en 10 kHz y pérdida de 2,9 dB en 16 kHz | Filtro sinc de 64 coeficientes: más de 65 dB en 1, 10 y 16 kHz (`PcmResamplerQualityTest`) |
| Reserva de sonido RAOP | 50 ms, cola de 0,5 s | 250 ms, cola de 2 s; un paquete perdido tiene 24 paquetes de margen para repetirse |
| Reserva de vídeo | 30 s | 50 s, con un límite de memoria entre 32 y 80 MB |
| Calidad inicial del vídeo adaptativo | La estimación por defecto de Media3 | 8 Mbit/s hasta la primera medición |

La reserva de sonido añade unos 0,2 s al inicio de la música.

## Duplicación de pantalla (2026-12-26)

Decisión de producto: volver a ofrecerla, con los cambios entre duplicación, vídeo directo y música como prioridad. Sustituye a la decisión del 2026-12-24.

**Implementado** y comprobado en el emulador con `scripts/check_mirroring.py`: 14 situaciones de imagen y 15 de cambios de modo. Validación en el TV con un iPhone real **pendiente**: puertas 2, 3, 10 y 32 a 34. El emulador no cubre FairPlay, iOS real ni AAC-ELD.

| Situación | Antes | Ahora |
|---|---|---|
| Primera imagen de 1 MB | Superaba el límite de 480 KB y cerraba la conexión | Límite de 4 MB |
| Decodificador ocupado | Se descartaban imágenes comprimidas | El móvil espera; no se descarta ninguna |
| Decodificador nuevo | Esperaba otra imagen completa, que iOS no repite | Repite desde la última completa (hasta 24 MB) |
| Inicio de la TV y regreso | La imagen no volvía | El decodificador sigue sin pantalla y la imagen vuelve al instante |
| Vídeo directo mientras se duplica | El sonido del móvil lo cerraba a los 4 s | El sonido de la duplicación espera a que termine el vídeo |
| Duplicar sobre música | Sin imagen | Imagen en 0,9 s |
| Fin de la duplicación | Quedaba la última imagen | Inicio en unos 2 s |

Política de cambios: manda lo último que la persona abre, un solo decodificador a la vez, y la última imagen se mantiene 1,5 s por si le sigue un vídeo.

## Barrido general de estabilidad y consumo (2026-12-26)

Revisión de todo el código contra los fallos publicados este mes en receptores de vídeo y audio. Validación en el TV: puertas 35 y 36 **pendientes**.

| Situación | Antes | Ahora |
|---|---|---|
| Android rechaza una conexión, por ejemplo con demasiados archivos abiertos | El puerto dejaba de atender para siempre y el TV seguía visible en el iPhone | Reintenta cada 0,25 s mientras el puerto siga abierto (`acceptNext`) |
| La conexión de música o de duplicación falla de forma inesperada | Podía cerrar el proceso receptor entero | Solo termina esa conexión |
| Un decodificador arranca y rechaza la primera imagen de la duplicación | Se elegía otra vez el mismo | Se prueba antes otro, también por software |
| Ningún decodificador declara el tamaño de la imagen | Pantalla negra | Se prueban todos como último recurso |
| Receptor en reposo | Un hilo despertaba 50 veces por segundo, siempre | Unas 2,5 veces por segundo |
| Memoria tras duplicar | Hasta 24 MB retenidos hasta la siguiente duplicación | Se libera al terminar |
| Llega contenido con la pantalla apagada | Se abría la app sin encender la pantalla | La pantalla se enciende. Solo con un envío nuevo, no al cambiar de canción |
| Volumen `NaN` | Pasaba al mezclador | Se ignora |

`scripts/check_background_availability.sh` mide los despertares de cada hilo y el encendido de la pantalla. Los fallos de decodificador y de conexión rechazada no se han provocado en un TV real.

## Auditoría usando la app (2026-12-26)

`scripts/walk_app.py` usa la app en el emulador como una persona: primer arranque, ajustes, música, vídeo, duplicación, pulsaciones al azar, salir y volver. Guarda una captura de cada momento y mide procesador, memoria y espera del sonido. Validación en el TV: puertas 37 a 40 **pendientes**.

| Situación | Antes | Ahora |
|---|---|---|
| Ajustes → Notificaciones → «Abrir» en la ficha de la app | Quedaban dos copias de la pantalla. La visible no recibía más música ni duplicación hasta reiniciar la app | Hay una sola pantalla (`singleTask`) |
| Atrás durante la duplicación | Se veía «Audio de AirPlay» unos segundos | Inicio directamente |
| Izquierda y derecha en la barra del vídeo | 1 % por pulsación: 0,9 s en un clip de 90 s y 72 s en una película de 2 h | 10 s, o el 5 % si el vídeo es corto. Mantener la tecla acelera |
| Inicio del televisor con un vídeo minimizado | «Unknown» | «Vídeo de AirPlay» si la app del móvil no envía título |
| Inicio del televisor con música minimizada | No aparecía, y las teclas multimedia no llegaban al móvil | Tarjeta con título, artista y carátula. Las teclas llegan al móvil |
| Ajustes | Cuatro filas con el mismo icono | Iconos propios y un apartado «Duplicar pantalla» |

`scripts/check_app_switching.py` y `scripts/check_mirroring.py` repiten los dos primeros fallos en cada cambio.

## Identidad de listas HLS y de canciones (2026-12-27)

Fallos reproducidos con secuencias deterministas en `FcupRequestsTest` y `RaopNowPlayingTest`, que fallan con el código anterior. Validación en el TV: puertas 41 y 42 **pendientes**.

| Situación | Antes | Ahora |
|---|---|---|
| Llega tarde la lista de un vídeo anterior, sin identificador y con la misma URL | Se usaba en el vídeo nuevo | Se descarta y se vuelve a pedir la del vídeo nuevo |
| Dos lectores esperan la misma lista y uno agota su plazo | El otro recibía un error aunque le quedara tiempo | Sigue esperando. Un lector nuevo hace otra petición, por si la primera se perdió |
| Cambio de canción sin marca de tiempo mientras se prepara la carátula anterior | La carátula anterior aparecía en la canción nueva | Se descarta |
| Canción nueva sin `FLUSH`, o tras un salto en la anterior | Heredaba el progreso y la duración | Empieza sin progreso hasta que llega el suyo |
| El emisor retira la carátula durante un salto | Volvía a aparecer | Sigue retirada |
| Dos carátulas seguidas de la misma canción | La primera podía llegar después y tapar la segunda | Gana la última. La que ya no sirve no se decodifica |
| El emisor completa el artista o el álbum de la misma canción | Perdía la carátula | Conserva carátula y progreso |

Una respuesta sin identificador se atribuye a la petición más antigua de su URL, es decir, supone que el emisor contesta en orden. Las respuestas con identificador no dependen de eso.

## Canal cortado y vídeos en directo (2026-12-27)

Reproducido en `FcupRequestsTest` y en el emulador (`check_faults.py --part playlists`). Validación en el TV: puerta 43 **pendiente**.

| Situación | Antes | Ahora |
|---|---|---|
| El canal se corta con una lista pedida y sin contestar | La carga esperaba hasta 8 s y fallaba | El canal nuevo repite la petición |
| La petición repetida recibe dos respuestas sin identificador y la segunda llega durante la recarga siguiente | La recarga recibía la lista antigua | Se descarta y se vuelve a pedir la recarga |
| La primera respuesta se perdió con el canal | — | Solo la recarga siguiente se pide dos veces. Las demás no se retrasan |
| Salto en un vídeo en directo | Se ignoraba | Se aplica |
| Varias pulsaciones rápidas en la barra del vídeo antes de que la pantalla se redibuje | Solo contaba una | Se suman todas |
| El emisor salta más allá del final de un directo | Se quedaba en el último instante y se paraba cada 2 s a esperar | Va al punto más reciente que se reproduce sin esperas |
| La red cambia mientras Android aún comprueba el nombre del servicio | Android 14 podía olvidar `_raop` o `_airplay` sin avisar, y el servicio no volvía a la red | No se retira un registro en curso. Si Android no contesta en 5 s, se registra otra vez |

No hay capturas de un iPhone que conteste sin identificador. El registro `<- FCUP response id=` muestra si lo envía: con `id=null` se aplican la segunda y la tercera fila, y con un número no hacen falta.

**Límite conocido, sin corregir:** sin identificador, si la segunda respuesta a la recarga repetida llega cuando ya ha empezado otra recarga, esa otra recibe la lista anterior (1, 2, 2 en vez de 1, 2, 3). Con identificador no ocurre. `FcupRequestsTest` fija ambos casos. No se añaden más reglas hasta saber con la puerta 43 si el iPhone contesta sin identificador.

El olvido de Android se midió en el emulador con `check_many_ipv6.sh`: 3 de 12 cortes de Wi-Fi. En uno de ellos el registro del sistema y los paquetes muestran que `_raop` no llegó a anunciarse. El emulador pasa a su red móvil durante el corte, así que equivale a una TV con otra red de respaldo, no a una que solo tiene Wi-Fi.

## Pausas, idioma y anuncio (2026-12-28)

Cuatro fallos o riesgos corregidos con código propio. Validación en el TV: puertas 46 a 49 **pendientes**.

| Situación | Antes | Ahora | Por qué así |
|---|---|---|---|
| Una app pausa la música sin enviar `FLUSH` | La TV mostraba «reproduciendo» y la barra avanzaba | Pausa a los 1,5 s sin sonido, en la posición del último sonido | No hay un temporizador en reposo. El número de paquete distingue una pausa de una red caída, y en ese caso la barra recupera lo perdido |
| Idioma del audio elegido en el móvil | La TV ponía el suyo | Se respeta el que la lista marca como elegido | Solo en listas que sirve el móvil. En los demás vídeos sigue mandando el idioma de la TV |
| Android deja de anunciar el servicio al cabo de horas | La TV desaparecía de la lista hasta reiniciar la app | Se comprueba cada 15 min. Si falta dos veces, o si Android no contesta al registrarla, la app se anuncia por sí misma | No se vuelve a registrar una y otra vez, ni se toca en equipos que nunca se ven a sí mismos |
| Vídeos web en Android 7 | Fallaban los sitios con certificados que ese Android no conoce | La app incluye esos dos certificados raíz | Solo en Android 7. No se aceptan certificados sin comprobar |

`check_app_switching.py` repite la pausa sin aviso y `check_faults.py --part playlists` el idioma elegido. En `check_many_ipv6.sh`, tras un corte de Wi-Fi, Android 14 dejó de contestar sobre `_raop` durante un minuto pese a tres registros nuevos. Ahora la app toma el relevo a los 15 s. No se han reproducido el olvido al cabo de horas ni los certificados de Android 7.

También se probó pedir al decodificador de la duplicación una velocidad de 120 o 60 imágenes/s y se **descartó**: no hay una mejora medida, y las dos pasadas del ritmo a 60 imágenes/s salieron en rojo. La misma prueba ya fallaba a veces sin ese cambio, así que no se le puede atribuir. Reabrir solo con una medida en un TV real.

También se retiraron dos órdenes de volumen que nadie enviaba y la preferencia de idioma de unos subtítulos que la TV no muestra.
