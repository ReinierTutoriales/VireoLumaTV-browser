# Política de estabilidad, navegación y modernización

Vigente desde 2026-10-07. Objetivo: mejorar el navegador TV preservando sus
recorridos críticos y detectar fallos antes de entregar versiones. No existe
una garantía técnica de cero regresiones; esta política exige pruebas y
mediciones adecuadas al riesgo. Aplica a colaboradores y agentes mediante
`AGENTS.md`, al trabajo mediante `ROADMAP.md` y a revisión mediante la plantilla PR.

El [plan detallado de ejecución](IMPLEMENTATION_PLAN.md) concreta tareas,
recorridos, mediciones y aceptación; mantiene separado lo propuesto de lo entregado.

## 1. Estado actual y restricciones reales

Base de esta política: `660c0db`. Las pruebas actuales cubren partes del
contrato, pero no toda la aplicación con WebView real. CI construye debug/release,
ejecuta pruebas Android/Javascript y controla el esquema Room; no ejecuta
actualmente la matriz completa en una TV física ni benchmarks de release.
La plantilla PR y AGENTS son reglas de trabajo: **no configuran por sí solos
protección de rama ni impiden un merge en GitHub**. No se ha modificado esa
configuración administrativa.

El repositorio usa WebView del sistema con AndroidX WebKit. La biblioteca
`androidx.webkit:webkit:1.18.0` coincide con la estable consultada el
30 de octubre de 2026 [O4]. Actualizarla no sustituye el proveedor Blink
instalado por Android/OEM, ni garantiza soporte de todas sus funciones.

Hay una WebView viva por política de recursos; otras pestañas guardan estado y
se reconstruyen al seleccionarlas. Es una implementación deliberada, no prueba
por sí misma de un motor defectuoso. Puede causar recargas o perder estado que
WebView no serializa; debe verificarse la restauración y nunca aceptar pantalla
vacía como efecto permitido de ahorro.

El bloqueador conserva reglas funcionales si falla la red, distingue resultados
UPDATED/PARTIAL/CACHED/ERROR y programa actualización cada 24 horas,
reintento parcial a las 6 horas y reintento de fallo de red a los 60 minutos. Los disparadores de primer plano, sesión larga y conectividad se implementaron
en el [lote adblock](audit/ADBLOCK_OFF_DEVICE_20261007.md); validar integración
y compatibilidad real en TV sigue pendiente.
No concluir que cada resultado CACHED significa fallo del bloqueador. Solo un
intento sin listas validadas y con todos sus fallos de transporte puede adelantar
el reintento al recuperar red. Una respuesta HTTP rechazada, un fallo TLS o una
lista inválida mantienen la espera, independientemente del orden de las réplicas.
Al cambiar de red predeterminada, solo se reintenta la página visible si su carga
había fallado.
Abrir Favoritos usa iconos almacenados, sin contactar con los sitios solo para
cargar la lista.

## 2. Contrato de navegación protegido

**Correcciones solicitadas en TV (2026-10-29):** la cápsula recorre horizontalmente
los controles habilitados, incluida la dirección; OK activa su edición. Cada pestaña
añade un botón de cierre alcanzable con mando. Favoritos se retira del menú y de
las sugerencias sin borrar su tabla ni los datos guardados. Las ventanas de páginas
requieren una activación nativa consumible salvo excepción explícita del sitio.
Estas correcciones requieren CI y validación física; no resuelven por sí solas
los sistemas antiadblock de los reproductores.


**Cambio de contrato (2026-10-27, petición del propietario):** la barra inferior flotante se sustituye por una
cápsula superior única con URL, Atrás, Adelante, Recargar, Inicio, escudo del bloqueador y menú. Cerrar pestaña
sigue disponible en el menú y también mediante la X de cada pestaña. Pulsación larga en el escudo abre el detalle del bloqueador. Los recorridos
N01–N06 se leen con esta cápsula; el resto de comportamiento no cambia. Pendiente de validación en Android TV.

**Búsqueda por voz eliminada (2026-10-27, petición del propietario):** no hay entrada de menú, atajo ni
callback. El permiso `RECORD_AUDIO` se conserva para el micrófono que piden las páginas web.

**Puntero y mando (2026-10-27, petición del propietario):** el clic con OK sigue siendo un toque de dedo; el
scroll de borde, el modo agarrar y el desplazamiento del puntero se envían a la página como rueda y hover de ratón.
El stick analógico mueve el puntero a velocidad proporcional; el hat del gamepad es su D-pad. «Navegar con los ejes
del joystick» desactivado apaga solo el stick. Pendiente de validación en Android TV.
Al salir de un vídeo a pantalla completa la página recupera el modo que tenía antes (puntero o D-pad
directo); N05 no fuerza el puntero.

**Interfaz solo oscura (2026-10-27, petición del propietario):** el tema de la aplicación es oscuro siempre;
se retiran el ajuste Tema y la paleta clara. Los fondos de la app, Inicio y el aviso de certificado
son negros, con texto claro, foco diferenciado y fuente sans-serif del sistema;
Inicio no ofrece una variante clara. «Oscurecer las páginas web» depende solo de su ajuste
(activado por defecto), ya no del modo noche del sistema. Pendiente de validación en Android TV.

**Inicio nativo (revisión en curso, 2026-11-03; en Compose desde 2026-11-08):** búsqueda, tarjetas y edición se dibujan
en Compose; el documento interno vacío conserva el historial y las claves de localStorage existentes.
El acceso a ese almacén se verifica contra la URL interna exacta antes de ejecutar y al recibir la respuesta;
ningún sitio recibe un puente nuevo. Favoritos se conserva en ambos modos; localStorage sigue usando
el perfil WebView aislado de cada modo. El foco no abre el teclado:
OK o clic lo solicita; Arriba desde búsqueda abre la cápsula. Las miniaturas conservan el límite de 480 px.
En modo edición, OK sobre YouTube, un favorito o un acceso ofrece moverlo, editar su dirección (solo
accesos) o quitarlo; quitar un favorito lo borra también de Favoritos tras confirmar. El orden se guarda
en `vireo.home.order.v1` del mismo almacén (petición del propietario, 2026-11-03).
Sin nuevas dependencias. Requiere CI del conjunto y validación física de mando antes de integrar.

**Sugerencias de dirección (2026-10-27, petición del propietario):** al editar la dirección se muestran hasta
seis sugerencias locales del historial en lugar de la tira de pestañas.
La retirada de favoritos del 29 de octubre deja la lista vacía en incógnito; no
se consulta historial normal ni se borran datos existentes.
Abajo entra en la lista sin cancelar la edición, Arriba vuelve al campo, OK abre la sugerencia y Atrás sigue N04.
El campo ya no prohíbe las sugerencias del teclado (`textUri`) ni abre el teclado a pantalla completa.
Nada sale del dispositivo. Pendiente de validación en Android TV con varios teclados.

**Cierre y escudo (2026-10-30, petición del propietario):** la X tiene un objetivo de 48 dp;
Derecha desde el título la enfoca y la Izquierda vuelve al título. OK cierra esa pestaña;
en diseños RTL se invierten esas direcciones para seguir la posición visual del cierre.
la pulsación larga en título o cierre conserva las opciones. Al cerrar con la cápsula abierta,
esta permanece abierta; cerrar una pestaña de fondo conserva la página activa y un cierre
repetido de una pestaña retirada no actúa. El escudo es verde habilitado y rojo pausado,
con variantes contrastadas al enfocar; el detalle sigue indicando si hay reglas cargadas.
Validación física pendiente.

**Rediseño TV (2026-10-28, petición del propietario):** interfaz nativa de Android TV con vistas
AppCompat, sin dependencias nuevas. El foco invierte el control (superficie clara, contenido oscuro) y lo
escala 1,1 (botones), 1,05 (pestañas y botones de texto) o 1,025 (filas), según el sistema de foco de TV.
Los controles del navegador son una capa superior sobre un degradado, dentro de los márgenes seguros de
48/27 dp; las pestañas reparten el ancho entre los márgenes para que quepan cuatro y «+» (198 dp en 960 dp), con la altura y el objetivo de foco de los comandos (40 dp en TV, 48 dp táctil; 2026-11-10). El menú de aplicación es un panel
lateral a la derecha con icono por entrada; Atrás lo cierra sin elegir. La vista previa de otra pestaña
ocupa la pantalla detrás de los controles, sin recortar. Cambios de título o URL
en otra pestaña no cambian la selección del mando. Las acciones y el orden de foco
(N01–N06) conservan las correcciones posteriores de controles deshabilitados y cierre de pestañas. Pendiente de validación en Android TV.

**Escala de foco y tarjetas de Inicio (2026-12-26):** la migración a Compose (#236) borró los animadores de foco y
los controles dejaron de crecer. `tvFocusScale` recupera la escala del rediseño TV: 1,1 en botones, 1,05 en
pestañas y botones de texto y 1,025 en filas, en 120 ms. Al pulsar vuelven a su tamaño, como TV Material. El foco
mantiene superficie oscura y borde blanco (paleta AMOLED, #227); no invierte los colores. Las tarjetas de Inicio
siguen los valores de `CardDefaults` de TV Material 1.1.0: contenedor `surfaceVariant` sin borde en reposo, borde
de 3 dp y escala 1,1 con foco, con 20 dp entre columnas. No usan el componente `Card` porque no responde a clics
de puntero. La escala solo afecta al dibujo: foco, clics y accesibilidad conservan los límites sin escalar, salvo
el título y la X, que crecen dentro de su pestaña, y la pista de los deslizadores, que responde donde se dibuja. Pendiente de validación física en Android TV.

**Identidad de VireoBrowserTV (2026-12-23):** el nombre visible de la aplicación es **VireoBrowserTV** y sustituye a VireoLumaTV (2026-11-11). Por decisión del propietario, el `applicationId` (`com.reiniertutoriales.vireobrowsertv`), el repositorio, la dirección de actualización, las clases y los archivos `VireoBrowserTV-<versión>-<abi>.apk` usan también ese nombre; las claves de firma no cambian. Para Android es una aplicación nueva: una instalación de VireoLumaTV no se actualiza a esta y sus datos se quedan en la antigua. La prueba de arranque comprueba que la base de datos de la 2.0.16 se sigue migrando. El logotipo aprobado el 2026-12-23 (anillo con la V plegada y el play, que hace de inicial, las letras ireoBrowser y debajo TV en cuatro colores, dibujadas con trazo redondo) se genera con `scripts/generate-brand-assets.py`. El banner de TV es un vector opaco de 160 × 90 dp con fondo negro hasta los bordes para que el lanzador aplique una sola máscara; Acerca de conserva las esquinas transparentes. El icono adaptativo y el favicon usan el anillo con la V. El escudo conserva verde/rojo y las superficies AMOLED siguen negras.

**Interfaz en Compose (2026-11-08, plan integral del propietario):** Ajustes, Inicio, Favoritos, Historial,
Descargas, diálogos, sugerencias, menú del puntero, aviso y atajo de tecla se dibujan con Compose y TV
Material sobre ComponentActivity/ComponentDialog; ya no hay AppCompat, Fragment ni RecyclerView. Se
conservan los contratos anteriores: el foco no ejecuta acciones ni abre el teclado (OK edita los textos
en un diálogo o en el campo), Atrás cierra antes la selección o el diálogo, las pestañas de Ajustes solo
cambian al activarse y los textos se aplican al cerrar. El idioma usa LocaleManager en Android 13+ y,
antes, un valor propio que se aplica en cada contexto base, migrando una vez el registro de AppCompat.
Antes de cambiar idioma se guardan los textos pendientes. Las operaciones de Ajustes pertenecen al
ciclo de vida de su diálogo: cerrarlo cancela el trabajo pendiente y cierra la confirmación de
actualización. La fila de actualización conserva el foco e informa cuando está ocupada; las pestañas
se desplazan horizontalmente cuando no caben en el ancho disponible.
Con dos teclas de dirección el puntero no va más rápido en diagonal. Pendiente de validación en Android TV.

Estos recorridos deben seguir funcionando después de cada cambio que toque
MainActivity, ActionBar, pestañas, cursor, shortcuts o fullscreen.

| ID | Recorrido | Resultado obligatorio |
| --- | --- | --- |
| N01 | Página → abrir cápsula | Cápsula visible con foco en Atrás cuando está habilitado, o en el primer comando habilitado; foco accionable. |
| N02 | Mover foco por la cápsula → Abajo → pestañas → Arriba → URL | Controles alcanzables, sin ocultar filas por recibir foco; buscar no abre IME hasta activar edición. |
| N03 | Cápsula Atrás/Adelante/Recargar/Inicio | Ejecutar una sola acción sobre la pestaña seleccionada; botones coherentes con historial. |
| N04 | Editar dirección → Atrás/cancelar | Cerrar IME/edición antes de alterar historial; no enfocar accidentalmente Salir. |
| N05 | Vídeo fullscreen → Atrás/control de salida → navegador | Cerrar custom view una vez y mostrar la cápsula en esa misma pulsación; foco en Atrás accionable, acceso a pestañas y retorno al puntero, sin navegar otra URL. Si la página entra en fullscreen con la cápsula abierta, cerrarla para poder restaurar su foco al salir. Otra pulsación de Atrás en los 800 ms siguientes no cierra esa cápsula. |
| N06 | Pestaña A → preview B → comando de la cápsula | Aplicar al contenido seleccionado B, sin quedarse apuntando a A. |
| N07 | Diálogo/selector/permiso → cancelar o volver | Resolver callback una vez con su propietario; foco vuelve al lugar correcto. |
| N08 | Atrás desde raíz | Secuencia (2026-11-08, TV-DB): en la página Atrás abre la cápsula; si esa cápsula la abrió Atrás y la pestaña no tiene historial, el siguiente Atrás sale al launcher. Con historial, o con la cápsula abierta de otro modo (menú, Arriba), Atrás la cierra como antes. En Inicio (pantalla raíz de la app, 2026-11-10, petición del propietario) Atrás cierra antes la edición de accesos y luego sale al launcher, con o sin cápsula e historial; si la cápsula previsualiza otra pestaña, Atrás vuelve a Inicio. |
| N09 | Mando OK, D-pad, pulsación larga, gamepad y puntero | Un gesto físico produce una acción; se conserva selección, scroll y clic en enlaces. |
| N10 | Incógnito, cambio de modo, muerte/recreación de renderer | Mantener separación de datos y navegación recuperable sin abrir pestañas normales como privadas o viceversa. |

La auditoría F01 señala el bucle de Atrás del sistema. **No es una instrucción
para quitar el menú, los botones inferiores o hacer que Atrás navegue siempre**.
Antes del arreglo, definir estados y transición de salida; conservar N01–N10.
La recomendación oficial de TV exige foco comprensible y salida por Atrás [O2].

## 3. Evidencia exigida y control de regresiones

| Tipo de cambio | Evidencia antes de integrar/entregar |
| --- | --- |
| Lógica funcional | Reproducción antes, prueba que detecta el defecto, después correcto y suites vecinas. |
| Navegación/barras/fullscreen | N01–N10 según impacto, rutas reales de eventos; pruebas con dobles no bastan para afirmar fullscreen de WebView real. |
| Adblock/popups/descargas | Fixtures deterministas de página legítima y abusiva, actualización fallida, descarga explícita y límites de memoria; además sitios reales para compatibilidad. |
| Persistencia | Estados válidos/inválidos, migración, cierre abrupto, concurrencia e incógnito; preservar datos del usuario. |
| UI visual | Comparación de capturas con estados normal/foco/pressed/disabled, overscan, texto largo y contraste; mando real cuando cambia geometría/foco. |
| Rendimiento/renderer | Release, mismo dispositivo/proveedor/página, varias repeticiones, app y renderer separados; trazas y métricas antes/después. |
| Dependencias/toolchain | Changelog oficial, matriz mínima/proveedor, suites y APK minificado; comprobar integración real, no solo resolución de Gradle. |
| Documentación | Coherencia, enlaces locales, diff limpio y separación entre implementado y propuesto. |

Suites de partida ya existentes, ampliar según fallo:

- Navegación: BrowserNavigationTest, CursorMenuFocusTest, CursorLayoutRecoveryTest,
  VirtualCursorPointerTest, CursorPointerMouseTest, RemoteInputContractTest, TabRowsTest
  y scripts/test-webview-controls.cjs.
- Pestañas/estado: SingleLiveTabTest, RendererRecoveryTest, AtomicTabSaveTest,
  ExitPersistenceTest e IncognitoSessionTabsTest.
- Bloqueo: AdblockUpdateTest, AdblockCacheTest, AdblockFilterListValidatorTest,
  AdblockListDownloaderTest, AdblockRequestClassifierTest y YouTubeAdblockControllerTest.
- Descargas/bridge: DownloadResourceTest, DownloadBackoffCancellationTest,
  BridgePagePolicyTest, UserActivationTrackerTest,
  IncognitoDownloadTest y scripts/test-home-page-security.cjs.

La estrategia usa pruebas pequeñas para feedback rápido y pruebas de integración
para recorridos reales, con una validación de release antes de distribuir [O1].
No fijar porcentajes de cobertura como sustituto de probar rutas críticas.

Cada PR funcional registra: SHA base, causa, alcance, contratos afectados,
comandos/resultados, SHA de CI, dispositivo/proveedor si procede, riesgos
pendientes y commit(s) a revertir. No marcar un pendiente como ejecutado.
Si aparece una regresión, detener la entrega afectada, conservar evidencia y
revertir el cambio causal o repararlo con prueba reproducible; no superponer
ajustes sin conocer la causa. Las migraciones deben revisarse antes de revertir.

## 4. Política de pestañas y recursos

Separar **seleccionada**, **cargando**, **lista**, **suspendida**, **restaurando** y
**fallida**. El usuario debe entender qué ocurrió y poder reanudar/reintentar.
Conservar URL/historial antes de suspender; si restoreState falla, cargar la URL
con fallback y sin anunciar éxito falso.

Objetivo de diseño: modos Ahorro y Equilibrado con carga en segundo plano
**acotada**, priorizando siempre la pestaña visible. Ahorro parte del modo
actual. Equilibrado debe evaluar una precarga adicional y concederla solo
bajo presupuesto medido, sin dar por seguro un número de WebViews por tener
2 GB. Si hay presión, suspender trabajo de fondo y conservar su estado. Los
umbrales y el modo predeterminado se decidirán con mediciones y validación;
no están implementados por este documento.

Condiciones para cambiar la política actual:

- Consultar isLowRamDevice y medir app + renderer; incluir vídeo/fullscreen.
- Coordinar pauseTimers/resumeTimers a nivel de proceso: son globales y la
  lógica actual depende de una sola vista viva. No copiarla por pestaña al
  añadir concurrencia.
- Limitar estados, bitmaps, tareas, bytes pendientes, red, precargas y caché
  de forma agregada; limitar trabajadores no limita la cola.
- Cancelar navegación/precarga cerrada o sustituida, mantener prioridad de
  interacción y evitar vídeo/audio de fondo no autorizado.
- Probar A→B→A, fallo de restauración, formularios, sesión, scroll, popups,
  pérdida del renderer, cambio de modo y presión de memoria.

La [captura de Inicio en CI](audit/WEBVIEW_MEMORY_CI_20261104.md) documenta el
PSS de app y renderer cuando Android lo entrega; no establece aún un presupuesto
para vídeo o precarga.

## 5. Política contra navegación y descargas abusivas

Adblock de recursos, creación de ventanas, navegación/redirecciones y descargas
son cuatro puntos distintos. Una lista de anuncios no cubre todos ellos.
No confiar solamente en isUserGesture: un clic en un anuncio puede ser un gesto
real y aun así abrir una cadena abusiva.

Diseñar decisiones con origen, pestaña/sesión, acción explícita, destino,
recursos solicitados y política por sitio. No convertir cada redirección HTTP
en un popup ni romper login/OAuth, pagos o enlaces target=_blank legítimos.

| Superficie | Comportamiento objetivo y aceptación |
| --- | --- |
| Reglas adblock | Actualización atómica; conservar última válida; resultados y fecha por fuente claros; reintento al recuperar conexión/primer plano con backoff y sin trabajos duplicados. Probar sesión larga y actualización manual durante carga. |
| Ventanas emergentes | Bloquear aperturas automáticas y ráfagas; controlar ventanas originadas por clic según política del sitio. Contador comprensible y excepción deliberada; ninguna pestaña/vista huérfana. |
| Descargas HTTP/blob/data/stream | Acción nativa Descargar o confirmación con origen, nombre y tipo; política decide antes de encolar. No generar un diálogo por cada anuncio: agrupar/rechazar ráfagas. Tokens de blob no sustituyen la política de todos los tipos de descarga. |
| Instaladores/enlaces externos | No instalar ni abrir aplicaciones por anuncio automáticamente; preservar descarga/acción explícita del usuario y flujo Android de permisos. |
| Excepciones por sitio | Alcance claro y reversible; no desactivar TLS ni Safe Browsing; preservar login, archivos y reproducción legítimos. |
| Certificados TLS de WebView | Cancelar siempre el error. El aviso de una navegación coincidente permite volver, no continuar. No reemplazar la página por un recurso con otra URL. [Contrato de Android](https://developer.android.com/reference/android/webkit/WebViewClient#onReceivedSslError(android.webkit.WebView,android.webkit.SslErrorHandler,android.net.http.SslError)). |

El bloqueo de una petición debe dejar UI operativa y mensajes limitados; nunca
crear un bucle de recargas, diálogos o pruebas JS que consuman CPU para «ganar»
a la publicidad. Compatibilidad perfecta con todas las webs no es garantizable.

Al combinar motores de reglas, una excepción ordinaria no anula un bloqueo
`$important` válido y una coincidencia ordinaria en un grupo no oculta una
importante de otro. Las condiciones `to=`/`denyallow=` siguen aplicándose tras
restaurar la caché. `json-edit` recorre propiedades propias de los datos, sin
alcanzar prototipos heredados; al eliminar índices de un array conserva la
selección original, aunque venga desordenada o repetida.

## 6. Modernización del motor, UI y dependencias

Evaluar APIs estables de AndroidX WebKit ya disponible: startup asíncrono,
seguimiento de navegación, control de favicons/duplicación y caché de perfil.
Usar feature checks y fallback para cada proveedor. Las notas oficiales de
1.17 describen navegación y control de caché/favicons; no prueban una mejora
para este repositorio sin medir [O4]. No sustituir el motor como primera medida.

La barra superior se renovará con tipografía legible a distancia, iconos
consistentes, superficies y espaciado coherentes, contraste y foco/pressed
visibles, tamaños adecuados al mando y transiciones breves. Conservar todas
sus acciones y relaciones con la barra inferior. Primero capturas de propuesta
y contrato de foco; después estilos; finalmente comportamiento si está
justificado. No migrar todo a Compose ni cambiar librería solo por apariencia.
Las guías TV centran la interacción en el foco [O3].

Antes de cada cambio de dependencias y cada release, consultar fuentes
oficiales actuales. Registrar versión instalada/candidata, canal, cambio útil,
compatibilidad, validación y revert. Por instrucción permanente del propietario
(2026-11-10), actualizar a la última estable oficial disponible sin solicitar
aprobación rutinaria; su disponibilidad basta para iniciar la actualización.
Adaptar consumidores y resolver e informar bloqueos demostrados; no sustituir
estables por alpha/beta/RC/nightly. Separar librerías de UI, WebKit, Room y
AGP/Kotlin/KSP en cambios distintos salvo versiones técnicamente acopladas.
No usar rangos dinámicos ni actualizar todo en lote. Una revisión periódica es
una tarea de mantenimiento propuesta; este documento no crea una automatización.

Medir arranque, respuesta del mando, cambio de pestaña, carga web, memoria y
vídeo. Evaluar Macrobenchmark/Baseline Profiles para rutas nativas; no asumir
que optimizan Blink/JavaScript/decoder. Los benchmarks de rendimiento real se
validan en dispositivo físico [O5]. No inventar mejoras porcentuales ni umbrales
antes de obtener una base repetible.

## Fuentes oficiales consultadas el 2026-10-07

- O1: https://developer.android.com/training/testing/fundamentals/strategies
- O2: https://developer.android.com/training/tv/get-started/navigation
- O3: https://developer.android.com/design/ui/tv/guides/styles/focus-system
- O4: https://developer.android.com/jetpack/androidx/releases/webkit
- O5: https://developer.android.com/topic/performance/baselineprofiles/measure-baselineprofile
- Memoria/renderer/permisos: fuentes y hallazgos en
  [auditoría oficial Android TV](audit/ANDROID_TV_LOW_RESOURCE_AUDIT_20261007.md).


## Sugerencias con puntero y selección de vídeo

Al editar la dirección, Abajo entra en las sugerencias: puntero dentro de la lista
si la página usa puntero, foco por filas en modo D-pad directo. OK elige, Arriba
desde el borde superior vuelve al campo y Atrás conserva el cierre de edición.
El puntero de la página permanece suprimido; el de sugerencias se dibuja encima
de sus filas y se reinicia al cerrar o perder foco. No se envían consultas de
autocompletado a proveedores externos.

Los comandos multimedia priorizan el elemento fullscreen, después vídeos
que intersectan el viewport y su reproducción/área visible, con audio como
alternativa aunque no tenga caja visual. El seek respeta
los rangos DVR; en vídeo de duración finita con metadatos permite currentTime
aunque el proveedor aún no informe rangos. No fuerza seek de un directo sin rango.
VP8, VP9 y AV1 se comprueban por separado; no se deshabilita VP8 por faltar VP9.
La enumeración de decodificadores se comparte una vez por proceso.
**Contrato del propietario (2026-11-02):** «Automática» (predeterminada) ajusta resolución,
fotogramas y profundidad de color a lo que informa el hardware. En «Automática» y en
«Sin límite», VP8, VP9 y AV1 sin decodificador por hardware se anuncian como no
disponibles a las páginas, aunque WebView pueda decodificarlos por software. No cambiar
esta política (incluido dejar que WebView decida en «Sin límite») sin decisión expresa
del propietario.
«Automática» no limita la resolución al tamaño de la ventana o del viewport: la
interfaz de muchas TV 4K se dibuja a 1080p y ese límite ocultaba 1440p y 2160p
(retirado por decisión del propietario, 2026-11-03).
Para vídeo de 10 bits, el límite de resolución y fotogramas debe venir del mismo
decodificador que declara el perfil de 10 bits; no combinar capacidades de dos
decodificadores para anunciar una combinación inexistente.
Las consultas permitidas de `mediaCapabilities.decodingInfo` conservan la promesa
y el resultado originales de WebView, incluidos `smooth`, `powerEfficient` y el
acceso DRM. La presencia de un decodificador no prueba fluidez ni eficiencia;
no sustituir esas respuestas por valores positivos ni añadir otra continuación.
YouTube conserva el reproductor de su web móvil, con las mismas rutas de filtros,
scriptlets y bloqueo de ventanas. Se descartan reproductores que desvíen peticiones
fuera del bloqueador. No se añade Media3 ni un reproductor YouTube incrustado.
El control de iframes de otro origen y la calidad adaptativa siguen dependiendo
del reproductor y del proveedor WebView.
Fuentes: https://developer.android.com/training/tv/get-started/navigation ;
https://html.spec.whatwg.org/multipage/media.html#dom-media-currenttime ;
https://developer.android.com/reference/android/media/MediaCodecInfo .
Prueba física con mando/teclado/proveedor WebView pendiente.


## Aviso de actualizaciones de la aplicación

El workflow de publicación distingue un resultado «no existe» de un error al
consultar GitHub. Antes de crear la release fija una etiqueta nueva al SHA del
APK verificado; no mueve etiquetas ni sobrescribe archivos existentes. Si la
publicación falla después de fijarla, comprobar su SHA y el estado de la release
antes de continuar manualmente; el workflow no borra ni reutiliza esa etiqueta.

La variante `generic` comprueba nuevas releases firmadas cada 24 horas. Mientras
la ventana está activa, un único temporizador dispara la siguiente comprobación;
se cancela al pausar y se recalcula al volver. Un fallo guarda un aplazamiento de
una hora que también se respeta al volver a la app o recuperar la conexión. Una release detectada durante
fullscreen o en segundo plano se conserva hasta poder mostrar el diálogo al salir
del vídeo o volver a la app. No se retrasa otra comprobación 24 horas hasta mostrar
ese aviso; una recreación anterior vuelve a comprobar. No se consulta ni muestra
en incógnito, `google` o `foss`, ni se instala sin aceptación del usuario. El aviso
y Ajustes comparten la descarga aceptada mientras vive la ventana. Si el sistema
pide autorización para instalar, se vuelve a verificar el APK antes de continuar;
rechazar el permiso no abre Ajustes otra vez por sí solo.

## Base de filtros sin conexión y trabajo repetido

En primera instalación o si faltan textos válidos, la suscripción predeterminada
puede recuperar las siete listas de `assets/adblock/baseline`. El manifiesto fija
fecha, fuentes, tamaños y SHA-256 del texto original comprimido. Los payloads
gzip usan extensión `.filterdata` y `noCompress` para evitar el tratamiento
implícito de `.gz` por Android y una segunda capa de compresión del APK. Se validan antes
de componer los `!#if`/`!#include` con el mismo preprocesador del runtime.
La copia válida guardada tiene prioridad; una suscripción personalizada no recibe
silenciosamente las reglas predeterminadas. La base no se marca como descarga
actualizada y no retrasa los reintentos existentes. Los fallos de actualización
mantienen el motor instalado; los siguientes arranques usan la caché compilada.

La recuperación local y la compilación se ejecutan en IO. Con bloqueo global
activado, el arranque espera de forma suspendida ese intento local antes de abrir
la página inicial; no espera la descarga. La señal se libera también en fallo o
cancelación. No garantiza bloqueo de todas las webs ni una actualización vigente
cuando no hay red. El paquete de fuentes comprimidas añade aproximadamente 2 MB;
el tamaño final de APK y el coste de primer arranque se comprueban por separado.

Las mutaciones cosméticas se agrupan por elemento y subárbol para evitar recorrer
repetidamente el mismo árbol dentro del lote de 250 ms. Se conservan las clases,
IDs, scriptlets, el límite existente de nombres y las posteriores mutaciones.
La prueba sintética de 100 avisos reduce 100 recorridos de ese subárbol a uno;
no es una medición de FPS, memoria ni tiempo en TV. YouTube conserva su filtro
dedicado, fuera de esta ruta de ocultación genérica, y aplica además los scriptlets
de las listas (2026-12-26): así un cambio de YouTube se corrige sin publicar un APK.
Ajustes permite desactivar solo esos scriptlets; el filtro dedicado sigue activo.
`page_filters.js` se registra antes que `youtube_adblock.js`, que envuelve las
funciones JSON. Pruebas: `scripts/test-page-filters.cjs`,
`scripts/test-youtube-adblock.cjs`, `YouTubeAdblockControllerTest`, `MainSettingsFocusTest`.

Guías oficiales: https://developer.android.com/topic/architecture/data-layer/offline-first
(local antes de red) y https://developer.android.com/topic/performance/threads
(trabajo costoso fuera de Main). Medición física de arranque, app/renderer y sitios
reales pendiente; no añadir timers, precargas o cambios de límites por intuición.

## Cobertura en toda la web con coste de TV (2026-12-26)

Cada fila indica qué se cambió, por qué y con qué se comprobó. Las medidas son del motor
nativo en x86, no de una TV; en TV quedan pendientes memoria, arranque y sitios reales.

| Cambio | Motivo | Comprobación |
|---|---|---|
| Listas AdGuard Base (sin EasyList) y AdGuard español/portugués | Cubren hosts publicitarios que las siete listas no bloquean: 95,9 % frente a 46,4 % en 4.914 hosts. La muestra es del propio catálogo de AdGuard; en la de otra lista (HaGeZi Pro) la mejora es de 35,6 % a 36,1 % | Medición con las listas de ese día |
| Las reglas que bloquean un servidor entero (`||host^`, sola o con una de `$third-party`, `$popup`, `$all`, `$document`) se guardan en una tabla de números (`native/adblock-jni/src/hosts.rs`) | Son más de la mitad de las reglas de red y el motor guardaba un registro completo por cada una. Ahorra memoria sin quitar ninguna regla. Las excepciones y los reemplazos los sigue decidiendo el motor | 430.496 peticiones con las nueve listas reales, la mitad solo ventanas emergentes, páginas y scripts: cero diferencias con el motor sin tabla. Prueba Rust `hostname_rules_decide_as_the_engine_does_and_survive_the_cache` |
| Las dos listas son opcionales y no van en el APK | Si su servidor falla, las otras siete deben actualizarse igual. Se piden de nuevo a las seis horas. Sin la primera descarga, la cobertura es la anterior | `AdblockUpdateTest` |
| No tienen permiso para scriptlets `trusted-*` | Solo lo tienen las listas de uBlock Origin, como en uBlock Origin | `RustAdBlockEngineTest` |
| `set-cookie-reload`, `prevent-refresh` y `close-window` | Las listas de AdGuard los nombran y sin ellos esas reglas no hacen nada. `set-cookie-reload` recarga una vez y solo admite valores inofensivos | `scripts/test-page-filters.cjs` |
| Los scripts del navegador no dejan ningún nombre en `window` (`InjectedScript.SHARED`) | Con la app abierta en un emulador, una página encontraba 14 nombres nuestros: fijos en la 3.1.13, aleatorios después, pero igual de anómalos. El estado compartido es ahora la respuesta de `Function.prototype.toString` a una función con nombre aleatorio, y el canal de descargas se retira de la página como ya se hacía con el de filtros | `scripts/test-*.cjs`, `InjectedScriptTest`, `YouTubeAdblockControllerTest` |
| Las funciones de vídeo y de YouTube que se sustituyen muestran el texto original | `canPlayType`, `isTypeSupported`, `JSON.parse` en YouTube y otras respondían `function () { [native code] }`, sin su nombre: bastaba leerlas para saber que estaban cambiadas | `scripts/test-media-policy.cjs`, `scripts/test-youtube-adblock.cjs` |
| La página no ve la hoja que oculta anuncios al leer `document.adoptedStyleSheets`, y la hoja genérica se crea con su primera regla | El texto de esa hoja nombraba todas las reglas en uso: un detector solo tenía que leerlo. Crear la hoja tarde evita trabajo en los iframes sin nada que ocultar | `scripts/test-page-filters.cjs`. En Chromium, 31 operaciones sobre la lista (añadir, quitar, ordenar, valores erróneos) responden como sin bloqueador, salvo el texto de un `TypeError` |
| El recorrido de clases e identificadores lee atributos en vez de `classList`, separa una vez cada texto repetido y consulta el reloj cada 16 elementos | Era casi todo el JavaScript que el bloqueador ejecuta en una página. Leer el reloj costaba más que leer el elemento, y `classList` crea un objeto por cada uno | `scripts/test-page-filters.cjs` y la tabla de coste al navegar |
| El sustituto de Google Publisher Tag responde «sin anuncio» | Antes no avisaba nunca: las páginas que esperan `slotRenderEnded` se quedaban esperando, y faltaban valores (`enums`, `_loaded_`) que delatan al sustituto | `scripts/test-adblock-surrogates.cjs` |

Coste en el motor:

| | Siete listas, antes | Nueve listas, sin la tabla | Nueve listas, con la tabla |
|---|---|---|---|
| Motor serializado | 9.335 KB | 13.808 KB | 9.857 KB |
| Pico de memoria al compilar | +40 MB | +65 MB | +57 MB |
| Tiempo de compilación | 296 ms | 367-497 ms | 250-387 ms |

Coste al navegar, en Chromium con la CPU cuatro veces más lenta, una página de 9.000 elementos y
ocho iframes, mediana de nueve cargas alternadas:

| | Antes | Ahora |
|---|---|---|
| JavaScript durante la carga | 131 ms | 83 ms |
| De ello, antes del primer script de la página | 34 ms | 29 ms |

El trabajo en cada iframe (unos 11 ms) y el cálculo de estilos no cambian de forma medible. Se probó a agrupar los selectores
`[class^="…"]` con `:is()`: la diferencia (unos 3 ms de 33) quedaba dentro de la variación entre
ejecuciones y no se incorporó.

Se descartó recortar las reglas de ocultación de AdGuard Base (decisión del propietario, 2026-12-26):
ahorraba 2 MB, pero dejaba a la vista anuncios que sirve la propia página. El tiempo por petición
varía entre ejecuciones más que entre configuraciones, así que no se afirma mejora ni pérdida de
velocidad al navegar.

Con la app abierta en emuladores de Android 16 (WebView 133), alternando versiones en el mismo
emulador, nueve cargas de cada web (Infobae, Marca, Daily Mail y Speedtest; suma de medianas):

| | 3.1.13 | Esta rama | Sin bloqueador |
|---|---|---|---|
| Peticiones que llegan a la red | 380 | 385 | 1.375 |
| Datos descargados | 11,2 MB | 11,2 MB | 21,3 MB |
| JavaScript ejecutado | 4,8 s | 4,9 s | 14,8 s |
| Trabajo total de la página | 13,1 s | 12,5 s | 34,7 s |
| Memoria del proceso de la app (mediana) | 115 MB | 122 MB | 144 MB |

La rama no navega más rápido que la 3.1.13: las diferencias entre ambas están dentro de la variación.
El abaratamiento del recorrido solo se nota en la página de prueba. Las dos listas nuevas cuestan unos
7 MB en la app. El script de la prueba está en la rama `auditoria/app-en-emulador`. YouTube, Fandom y
los sitios con DataDome rechazan a los servidores de GitHub también sin bloqueador, y quedan sin probar.

Lo que una página todavía puede detectar: que un elemento con nombre de anuncio está oculto, y las
funciones sustituidas (también la lectura de `adoptedStyleSheets`) si las compara con las de un
iframe limpio. WebView no ofrece un modo de evitarlo sin perder esas funciones.

Qué se escapa todavía, contrastado con catálogos ajenos a las listas del navegador:

- De 30 direcciones habituales de anuncios y rastreo se bloquean 27.
- De los 12.785 hosts de HaGeZi Pro que no se bloquean, los revisados son sobre todo tiendas falsas,
  suplantaciones, casinos y telemetría de teléfonos, no anuncios incrustados en páginas.
- El catálogo de Disconnect incluye 499 hosts de Admiral, un proveedor de avisos contra
  bloqueadores, que no se bloquean por nombre. uBlock Origin los trata con scriptlets por sitio, que
  ya se aplican; bloquear los hosts puede activar su aviso de reserva y aquí no hay forma de probarlo
  en sitios reales, así que no se añaden.

## Segunda auditoría de código (2026-12-23)

- Una página que asigna `document.adoptedStyleSheets` conserva la hoja que oculta anuncios
  (`page_filters.js`). Prueba: `scripts/test-page-filters.cjs`.
- Los scripts del navegador no dejan nombres enumerables en `window`, y las funciones que
  sustituyen siguen mostrándose como nativas. Pruebas: `scripts/test-*.cjs`.
- Una descarga guardada como activa sin tarea que la ejecute se lista como fallida y puede
  eliminarse; una que aún conecta ofrece Cancelar. Prueba: `DownloadStateTest`.
- Al cerrar una pestaña con su ventana emergente al lado, su WebView se suelta antes de mostrar
  la emergente. Una pestaña que navegó detrás de su emergente muestra su dirección actual.
  Prueba: `BrowserNavigationTest`.
- El receptor DLNA rechaza un volumen o una posición que no puede leer en vez de aplicar 100 o 0,
  sigue las redirecciones al cargar fotos y mantiene visibles los controles mientras se usan.
  Pruebas: `DlnaMediaRendererServerTest`, `DlnaPlayerDialogTest`.
- El volumen cero de un vídeo enviado desde el teléfono se informa como cero. Prueba:
  `scripts/test-webview-controls.cjs`.
- Una ventana que su página escribe o genera (recibo, impresión, blob) se muestra, y una de pago o
  acceso dispone de 8 s para cargar; si sigue vacía se cierra. Pruebas: `BrowserNavigationTest`,
  `scripts/test-webview-controls.cjs`.
- Los archivos cebo de `adblockanalytics.com` se cargan: no son anuncios y bloquearlos delata al
  navegador. Prueba: `AdblockDecisionCacheTest`.
- Las reglas de un reproductor incrustado se aplican a las peticiones de su propio iframe, y las
  excepciones genéricas `#@#` de las listas dejan visibles los elementos cebo. Pruebas:
  `AdblockRequestClassifierTest`, `RustAdBlockEngineTest` y las pruebas Rust del puente.
- Un fallo de red o del servidor no cambia la pantalla que conocen los teléfonos vinculados; sus
  órdenes solo llegan a la pestaña del envío, y una pausa durante la carga se respeta. Pruebas:
  `LoungeSessionTest`, `YouTubeCastReceiverTest`, `DlnaPlayerDialogTest`.
- La fila enfocada respeta el margen inferior seguro y borrar un favorito o una descarga deja el foco
  en el vecino. Pruebas: `SettingsTabsTest`, `FavoritesPanelTest`, `DownloadDeletionTest`.
