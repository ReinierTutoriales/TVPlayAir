# Política obligatoria de actualización tecnológica — TVPlayAir

Fecha: 2026-11-21. Política permanente del proyecto.

## Regla

En cada cambio de implementación o publicación se revisan **todas** las versiones directas y transitivas: Gradle, AGP, Kotlin, Android SDK/NDK/CMake, Compose BOM, Activity, TV Material, Media3, Oboe, BouncyCastle, librerías nativas y herramientas CI. No mantener versiones antiguas por comodidad ni solicitar autorización reiterada para actualizar. Evaluar también beta/RC/alpha cuando exista una mejora pertinente para continuidad multimedia, seguridad o rendimiento.

**Última disponible no significa sustituir una versión estable por un snapshot no publicado.** Seleccionar la versión publicada y verificable más reciente en el canal decidido, documentar el canal, requisitos, compatibilidad y resultados. Preferir estable cuando el prerelease no aporte beneficio comprobable; no inventar versiones ni checksums.

## Procedimiento obligatorio

1. Leer versiones reales de catálogos, wrapper, build scripts, lockfiles, CI y submódulos nativos.
2. Consultar fuentes oficiales (Google AndroidX/Media3/AGP, JetBrains Kotlin, Gradle, Google Oboe, proveedores nativos); registrar versión, fecha, enlace y canal.
3. Actualizar por grupos compatibles (toolchain, SDK/Compose, multimedia, seguridad), migrar APIs eliminadas y corregir deprecaciones.
4. Ejecutar build, lint, tests JVM, instrumentadas y tests de transición multimedia; medir regresiones.
5. No declarar actualización completa si alguna versión sigue pendiente, el build falla o la compatibilidad no se ha demostrado.
6. Revisar dependencias transitivas y CVEs, generar evidencia CI y registrar excepciones con fecha de revisión.

## Correcciones adelantadas de Media3 (2026-12-28)

Media3 sigue en 1.12.0-rc02. Su rama `main` corrige fallos que no están en esa versión ni en la rama `release-1.12.0`. Al adoptar una versión que los incluya, retirar lo adelantado aquí.

| Corrección en Media3 | En TVPlayAir |
|---|---|
| [Directo que pierde su fecha](https://github.com/androidx/media/commit/3b094b94bf754b068add8390d6276b266c57cc46) | **Reproducido y corregido** en `CorrectedHlsPlaylists.kt`. Con la rc02, el vídeo se paraba al cambiar de programa y no volvía |
| [Archivos con dos puntos en el nombre](https://github.com/androidx/media/commit/f98888cf2457297a723dc586c633aacaa4c64730) | **Reproducido y corregido** en `HlsReferences.kt`, también en las listas que pasan por el teléfono |
| [Parar un decodificador que falló, API 30 a 32](https://github.com/androidx/media/commit/ac3897139f4a05c53c86ba6a0cf39c73f8f77e08) y [sonoridad, API 35 o posterior](https://github.com/androidx/media/commit/9c491992181220f599b84f3830d96684b11c0d63) | **Mitigado, sin reproducir**: el vídeo se prepara otra vez, con tres intentos como máximo (`isCodecStateError`), en vez de terminar |
| [Retroceso en LL-HLS](https://github.com/androidx/media/commit/c3c882d538a6f7e3b6abb19e49a6126b556be0e1) | No se da: exige conservar lo ya visto, y el reproductor no lo hace |
| [Fuga de memoria en Fire TV Stick 4K (AFTKM)](https://github.com/androidx/media/commit/149bb40d2b9251c0f04b5dd181bccc22115a5350) | Solo ese modelo. Esperar a la versión publicada |

Los dos primeros se comprueban con `scripts/check_live_playlists.py`. Falta un directo con cambio de programa en un TV real.

## Estado verificado 2026-12-26

| Componente | Antes | Ahora | Motivo y fuente |
|---|---|---|---|
| Kotlin y complemento de Compose | 2.4.21 | **2.5.0** | Última estable, y la que AGP 9.6 usará por defecto. [Novedades](https://kotlinlang.org/docs/whatsnew25.html) |
| `gradle/actions/setup-gradle` | 6.4.1 | **6.5.0** | Última publicada |
| `actions/download-artifact` | 7.0.0 | **8.0.2** | Última publicada |
| `actions/upload-artifact` | 7.0.0 | **7.0.2** | Última publicada |
| NDK | 30.0.16248370 | 30.0.16248370 | Última estable; r31 sigue en beta. [Anuncios](https://groups.google.com/g/android-ndk-announce) |

Dependabot revisa cada semana Gradle y las acciones de CI (`.github/dependabot.yml`). El NDK, CMake y el SDK se revisan a mano.

`targetSdk` sigue en 35: subirlo cambia los permisos de red local y de segundo plano, no la calidad ni la velocidad. Requiere una prueba propia en el TV. Google Play exige 34 a las apps de Android TV ([requisitos](https://developer.android.com/google/play/requirements/target-sdk)). El nivel 37 bloquea la red local sin un [permiso nuevo](https://developer.android.com/privacy-and-security/local-network-permission).

### Fallos recientes contrastados el 2026-12-26

| Fallo publicado en proyectos de vídeo y AirPlay | En TVPlayAir |
|---|---|
| Android 14 deja de anunciar el equipo si la red reparte muchas direcciones IPv6 | **Reproducido y corregido**. Con 14 direcciones más, Android 14 no logra enviar ningún anuncio y solo responde si el teléfono pregunta; con 60 tampoco responde y el equipo desaparece. Con 6 o más, la app se anuncia sola con su dirección IPv4 (`MdnsResponder`) y se ve en ambos casos. Prueba: `ADDRESSES=60 scripts/check_many_ipv6.sh app.apk` |
| El identificador del mando remoto pierde los ceros iniciales | Ya cubierto (`isSameDacpService`) |
| Lista HLS sin extensión `.m3u8` | Ya cubierto (se repite como HLS) |
| `/scrub` o `/rate` sin valor o con `nan` | Ya cubierto (se ignoran) |
| Segundo canal `/reverse` de otra sesión | Ya cubierto (canal en espera) |
| Volver a duplicar antes de que acabe un vídeo | Ya cubierto y medido (`check_mirroring.py`) |
| Fuga de memoria en Fire TV Stick 4K al pasar un decodificador de una superficie provisional a la pantalla | Sin corrección publicada. No ocurre con `MediaCodec` directo, que es lo que usa la duplicación |

## Estado verificado 2026-12-24

| Componente | Antes | Ahora | Motivo y fuente |
|---|---|---|---|
| Oboe | 1.11.0 | **1.11.2** | Corrige un fallo en el callback de datos introducido en 1.11.0 y retira un bloqueo global de esa ruta. [Versiones de Oboe](https://github.com/google/oboe/releases) |
| Media3 | 1.11.1 | **1.12.0-rc02** | Excepción pedida por el propietario el 2026-12-24: última candidata, con correcciones de búfer y decodificador. [Notas de versiones](https://developer.android.com/jetpack/androidx/releases/media3) |
| AGP | 9.5.2 | **9.5.3** | Última estable. 9.6.0 sigue en RC. [Versiones de AGP](https://developer.android.com/build/releases/gradle-plugin) |
| Gradle | 9.9.1 | **9.9.4** | Última estable, con SHA-256 fijado en el wrapper. [Versión vigente](https://services.gradle.org/versions/current) |
| Compose BOM | 2026.11.01 | **2026.12.00** | Última estable. [Versiones del BOM](https://developer.android.com/develop/ui/compose/bom/bom-mapping) |
| Activity Compose | 1.13.0 | **1.13.1** | Última estable. [Notas de versiones](https://developer.android.com/jetpack/androidx/releases/activity) |
| BouncyCastle | 1.87 | 1.87 | Es la última publicada. |
| Compose Material 3 | no se usaba | **la del BOM 2026.12.00** | Solo los indicadores de progreso de Material 3 Expressive, que TV Material 1.1.0 no incluye. [Notas de versiones](https://developer.android.com/jetpack/androidx/releases/compose-material3) |

Excepciones, por revisar en la próxima actualización:

- TV Material 1.1.0 es la última publicada. [Notas de versiones](https://developer.android.com/jetpack/androidx/releases/tv)
- Media3 usa una candidata (rc02, 2026-12-21). Las notas de la rama `main` fechan la estable el 2027-01-06. Pasar a ella entonces.
- CMake 4.4.5 y la plataforma 37.2 se adoptaron el 2026-12-28, ambas estables en el SDK. `targetSdk` no cambia.
- No se revisaron las CVE de las dependencias transitivas.

### Ramas de desarrollo revisadas el 2026-12-24

| Proyecto | Qué hay sin publicar o en RC | Decisión |
|---|---|---|
| [Media3 1.12.0-rc02](https://github.com/androidx/media/blob/main/RELEASENOTES.md) | Atasco en búfer cuando retrocede la posición de `AudioTrack`; salto de posición al reintentar tras buscar; bloqueo del decodificador H.264 en Xiaomi TV Stick 4K | Adoptada. Pasar a la estable cuando se publique |
| Media3 `main`, posterior a 1.12.0 | Directos HLS con discontinuidades; fallo al liberar `MediaCodec` en API 30 a 32; fuga de memoria en Fire TV Stick 4K | Sin versión publicada. Vigilar |
| [Oboe `main`](https://github.com/google/oboe) | Después de 1.11.2 solo cambian OboeTester y los ejemplos | Ya incluido |
| TV Material | No hay versión posterior a 1.1.0 | Ya incluido |

No se revisaron las ramas de desarrollo de Kotlin, AGP, Gradle, Compose ni BouncyCastle.

## Condición de cierre

Una versión solo se considera actualizada cuando el inventario completo, la compilación, las pruebas y las excepciones están documentados. Este documento es una política, no una afirmación de que la migración completa haya concluido.
