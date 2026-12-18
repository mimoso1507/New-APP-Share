# APK Extractor

App de Android que lista las apps instaladas en tu teléfono y guarda el APK de la que elijas
dentro de un archivo ZIP. Pensada para respaldar apps propias o compradas y luego modificarlas.

## Qué hace

1. Muestra tus apps instaladas (con buscador; las del sistema se pueden mostrar con una casilla).
2. Tocas una app → **Guardar ZIP** → eliges dónde guardarlo (Descargas, Drive, etc.).
3. Al terminar puedes **Compartir** el ZIP directamente (WhatsApp, Gmail, Drive…).

El ZIP se llama `<Nombre de la app>_v<versión>.zip`. Contenido:

```
info.txt                     nombre, paquete, versión, minSdk/targetSdk y huella SHA-256 de la firma original
apks/<Nombre>_v<versión>.apk  APK principal, con el nombre y versión de la app (ej. WhatsApp_v2.24.1.apk)
apks/split_config.*.apk      solo si la app viene en partes (split APKs, típico de Play Store)
```

### Opción: incluir datos descargados

En el diálogo de cada app hay una casilla **Incluir también los datos descargados**. Si la marcas,
el ZIP lleva además una carpeta `datos/` con lo que encuentre en `Android/data/<paquete>` y
`Android/obb/<paquete>` (contenido que la app bajó después de instalarse, como paquetes de juegos).

Qué permite Android sin root:

| Android | Android/data y Android/obb de otras apps |
|---|---|
| 10 o menos | Se leen directo (pide permiso de almacenamiento una vez) |
| 11 y 12 | Se abre el selector de carpetas en la ruta; tocas "Usar esta carpeta" |
| 13 o más | El sistema normalmente lo bloquea; se puede omitir o elegir otra carpeta |

Los datos internos (`/data/data/<paquete>`: sesión, configuración, bases de datos) no se pueden
leer sin root en ninguna versión.

No necesita root ni permisos de almacenamiento. Usa el permiso `QUERY_ALL_PACKAGES` para poder
ver todas las apps en Android 11 o superior. Funciona desde Android 6.0 (API 23).

## Cómo obtener el APK instalable

### Opción A: GitHub (sin instalar nada en tu PC)

1. Crea un repositorio vacío en GitHub y sube esta carpeta completa (incluida `.github/`).
2. GitHub Actions compila solo. Ve a la pestaña **Actions** → la última ejecución →
   descarga el artefacto **ApkExtractor** (es un ZIP con `app-release.apk` adentro).
3. Pasa el APK al teléfono e instálalo (permite "instalar apps desconocidas" cuando lo pida).

### Opción B: Android Studio

1. Abre esta carpeta con Android Studio (File → Open).
2. Espera a que termine "Gradle sync".
3. Build → Build APK(s). El APK queda en `app/build/outputs/apk/`.
   O conecta el teléfono por USB y presiona ▶ Run.

### Opción C: línea de comandos (con Android SDK instalado)

```
./gradlew assembleRelease
```

El APK de salida va firmado con la llave de depuración, así que se instala sin configurar nada más.

## Siguiente paso

Mándame el ZIP que genera la app junto con lo que quieres cambiar. Yo lo descompilo
(apktool/jadx), hago los cambios, lo vuelvo a compilar y firmar, y te devuelvo el APK.
Nota: al refirmar, la firma cambia, así que hay que desinstalar la versión original antes de
instalar la modificada (y se pierden sus datos si no se respaldan).
