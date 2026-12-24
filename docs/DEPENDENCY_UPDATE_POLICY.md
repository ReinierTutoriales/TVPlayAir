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

Excepciones, por revisar en la próxima actualización:

- Kotlin sigue en 2.4.21. La versión 2.5.0 se publicó el 2 de diciembre de 2026 y cambia el compilador y el plugin de Compose, por lo que requiere un cambio propio. [Versiones de Kotlin](https://kotlinlang.org/docs/releases.html)
- TV Material 1.1.0 es la última publicada. [Notas de versiones](https://developer.android.com/jetpack/androidx/releases/tv)
- Media3 usa una candidata (rc02, 2026-12-21). Las notas de la rama `main` fechan la estable el 2027-01-06. Pasar a ella entonces.
- NDK 30.0.16248370 y CMake 4.1.2 se mantienen. No se comprobó si existe una versión posterior.
- No se revisaron las CVE de las dependencias transitivas.

### Ramas de desarrollo revisadas el 2026-12-24

| Proyecto | Qué hay sin publicar o en RC | Decisión |
|---|---|---|
| [Media3 1.12.0-rc02](https://github.com/androidx/media/blob/main/RELEASENOTES.md) | Atasco en búfer cuando retrocede la posición de `AudioTrack`; salto de posición al reintentar tras buscar; bloqueo del decodificador H.264 en Xiaomi TV Stick 4K | Adoptada. Pasar a la estable cuando se publique |
| Media3 `main`, posterior a 1.12.0 | Directos HLS con discontinuidades; fallo al liberar `MediaCodec` en API 30 a 32; fuga de memoria en Fire TV Stick 4K | Sin versión publicada. Vigilar |
| [Oboe `main`](https://github.com/google/oboe) | Después de 1.11.2 solo cambian OboeTester y los ejemplos | Ya incluido |
| TV Material | No hay versión posterior a 1.1.0 | Ya incluido |
| [Shairport Sync `development`](https://github.com/mikebrady/shairport-sync/blob/development/RELEASENOTES-DEVELOPMENT.md) | Un límite de tiempo estricto en el canal de eventos cortaba sesiones sin aviso; una sesión nueva solo reemplaza a otra cuando negocia audio | TVPlayAir ya sigue ambas reglas. Se añade su control de los parámetros de audio de `SETUP` |
| [UxPlay `master`](https://github.com/FDH2/UxPlay) | FairPlay v2, que usa Música en macOS | TVPlayAir no lo admite. No afecta al iPhone. Requiere trabajo propio |

No se revisaron las ramas de desarrollo de Kotlin, AGP, Gradle, Compose ni BouncyCastle.

## Condición de cierre

Una versión solo se considera actualizada cuando el inventario completo, la compilación, las pruebas y las excepciones están documentados. Este documento es una política, no una afirmación de que la migración completa haya concluido.
