
# OmniSupport AI

Monorepo MVP para una bandeja de soporte multitenant con una API en Spring Boot, un dashboard en React y un worker en TypeScript/Inngest. La búsqueda de conocimiento usa búsqueda de texto completo de PostgreSQL; no requiere pgvector ni embeddings.

## Servicios

- `core-java`: API REST en Java 21 / Spring Boot, verificación JWT de Supabase, validación de membresías por tenant, migraciones de esquema con Flyway y búsqueda de texto en PostgreSQL.
- `frontend-react`: Dashboard en React/TypeScript con inicio de sesión de Supabase, organizaciones, historial de conversaciones y gestión de conocimiento en texto.
- `ai-worker-ts`: Receptor de webhooks entrantes, job de Inngest, consulta de conocimiento, generación de respuestas con LLM y persistencia de respuestas.

## Configuración local

1. Copia `.env.example` de la raíz a `.env` y configura los valores de base de datos, worker, webhook y LLM. El backend los lee directamente desde las variables de entorno del proceso; PowerShell no carga `.env` automáticamente.
   Configura `CORS_ALLOWED_ORIGINS` como una lista separada por comas de orígenes exactos del frontend (por ejemplo `http://localhost:5173,https://support.example.com`). Se rechazan comodines y rutas URL.
2. Configura `VITE_SUPABASE_URL`, `VITE_SUPABASE_ANON_KEY` y `VITE_CORE_API_URL` en `frontend-react/.env.local`.
3. Copia `ai-worker-ts/.env.example` a `ai-worker-ts/.env`. Usa los mismos valores de `WORKER_API_KEY` y `WEBHOOK_SECRET` que emplea la API principal o el entorno raíz.
4. En PowerShell, carga los valores de la API principal en la sesión actual antes de arrancar:

   ```powershell
   $env:DB_URL = "jdbc:postgresql://localhost:5432/omnisupport"
   $env:DB_USER = "postgres"
   $env:DB_PASSWORD = "< contraseña de base de datos>"
   $env:SUPABASE_URL = "https://<proyecto>.supabase.co"
   $env:WORKER_API_KEY = "<valor aleatorio compartido>"

5. Instala las dependencias una vez:

PowerShell
Set-Location frontend-react; npm install
Set-Location ..\ai-worker-ts; npm install
Asegúrate de tener Maven 3.9+ y Java 21 disponibles en PATH. Al iniciar la API por primera vez, Flyway crea las tablas de OmniSupport en la base de datos PostgreSQL configurada. El emisor JWT se deriva como ${SUPABASE_URL}/auth/v1 manteniendo habilitada la verificación JWKS ES256.

Regístrate desde el dashboard o crea/invita un usuario en Supabase Auth. La confirmación de correo y recuperación de contraseña siguen la configuración del proyecto en Supabase.

Inicia Inngest Dev Server en otra terminal si vas a procesar eventos en local:

PowerShell
npx inngest-cli@latest dev
Desde la raíz del repositorio, levanta los servicios disponibles en ventanas separadas de PowerShell:

PowerShell
.\start-dev.ps1
Endpoints principales
GET /api/health — comprobación de estado/vida del servicio.

GET /api/organizations / POST /api/organizations — gestión autenticada de organizaciones.

GET /api/organizations/{id}/members — lista IDs de miembros, correos conocidos, roles y fechas de ingreso.

GET /api/organizations/{id} / PATCH /api/organizations/{id} — consulta detalles de la organización; solo los owners pueden renombrarla.

POST /api/organizations/{id}/invitations — crea una invitación válida por siete días para un correo y rol (admin, agent o viewer). El token devuelto se muestra una sola vez; compártelo por un canal de confianza.

POST /api/invitations/accept — acepta una invitación usando su token estando autenticado con el correo invitado.

PATCH /api/organizations/{id}/members/{userId}/role — cambia el rol de un miembro (owner, admin, agent o viewer).

DELETE /api/organizations/{id}/members/{userId} — revoca una membresía.

GET /api/organizations/{id}/conversations — bandeja filtrada por tenant.

POST /api/organizations/{id}/conversations/{conversationId}/messages — respuesta de agente.

PATCH /api/organizations/{id}/conversations/{conversationId}/human-takeover — toma el control humano o devuelve la conversación a la IA sin cambiar su estado.

PATCH /api/organizations/{id}/conversations/{conversationId}/status — actualiza el estado independiente open, pending o closed.

GET /api/organizations/{id}/knowledge/search?q=... — búsqueda de texto completo en PostgreSQL.

POST /webhooks/inbound en el worker — acepta un mensaje entrante usando X-Webhook-Secret.

POST /webhooks/evolution en el worker — recibe eventos messages.upsert de Evolution.

GET /api/inngest en el worker — endpoint de funciones de Inngest.

Notas de arquitectura y entrega
Las respuestas en conversaciones y cambios de estado están disponibles para owners, admins y agents. Los cambios en conocimiento están disponibles para owners y admins; todos los miembros de la organización pueden leer conversaciones, mensajes y buscar en conocimiento. Las membresías históricas pueden no tener correo electrónico hasta que el usuario se agregue mediante los flujos actualizados de organización/invitación. El envío automático de invitaciones por correo no está configurado; distribuye el enlace con el token devuelto de forma segura.

Solo los owners pueden renombrar una organización, asignar el rol owner o gestionar membresías de owners/admins. Los admins pueden invitar agents/viewers y cambiar o quitar esos roles, pero no pueden modificar owners ni admins. Las invitaciones almacenan solo un hash SHA-256 del token, vencen a los siete días y solo pueden aceptarse por un usuario autenticado en Supabase cuyo correo en el JWT coincida con la invitación. El frontend puede abrir un borrador de correo o copiar el enlace; no hay un proveedor de envío de correos configurado.

V3 agrega un índice único parcial para permitir una invitación no aceptada por organización y correo normalizado. Las invitaciones activas no se reemplazan en silencio; las peticiones repetidas devuelven 409 Conflict y conservan el enlace ya emitido. Las invitaciones vencidas pueden reemitirse rotando de forma atómica el hash del token almacenado. V3 revisa si ya existen invitaciones pendientes duplicadas y falla sin borrar ni reescribir filas si encuentra alguna.

El webhook normalizado del worker acepta organizationId, channel, externalId, content y el campo opcional contactName; los canales distintos de WhatsApp siguen persistiendo respuestas de IA en OmniSupport. El mapeo de instancias de Evolution se configura en ai-worker-ts/.env mediante EVOLUTION_INSTANCES (ID de organización, nombre de instancia, URL base de la API y API key de Evolution). Configura EVOLUTION_WEBHOOK_SECRET con un secreto compartido independiente y define en los encabezados personalizados del webhook por instancia de Evolution x-omnisupport-secret con ese valor antes de activar el webhook. El worker rechaza webhooks de Evolution cuando este secreto falta o no es válido. Evolution 2.3.8 incluye una propiedad apikey en los payloads de webhook, pero OmniSupport deliberadamente no usa ese campo del cuerpo como autenticación del webhook.

Para mensajes WhatsApp con LID, OmniSupport conserva `key.remoteJid` como identificador de conversación y usa `remoteJidAlt` como destinatario telefónico solo si el JID es válido. Sin un alternativo telefónico, el worker intenta enviar el LID original sin transformarlo en número. En Evolution 2.3.8, el DTO de `sendText` define `number` como string y `createJid` conserva los valores terminados en `@lid`; esto confirma que se puede intentar el identificador exacto, no que WhatsApp acepte cada envío LID. La operación `chat/whatsappNumbers` puede devolver un JID telefónico si Evolution ya tiene esa asociación en caché; para un LID sin asociación devuelve el propio LID, así que no resuelve cualquier LID a un número. Cuando no existe destinatario utilizable, la respuesta de IA se guarda y el outbox queda `failed`; los rechazos del proveedor se registran mediante el flujo de reintentos existente.

Las respuestas de IA y de agentes hacia WhatsApp se guardan en la tabla persistente evolution_outbox. Después del commit, Java envía una señal autenticada al worker, que publica `omnisupport/outbox.ready` en Inngest para iniciar el despacho sin esperar el cron. Configura `WORKER_BASE_URL` en el entorno de ejecución de Java con la URL accesible del worker (por defecto local: `http://localhost:3001`); la señal usa el `WORKER_API_KEY` compartido existente. El cron `* * * * *` permanece como recuperación de registros pendientes. Ambos disparadores usan el mismo claim con lease y la misma autorización de Java; despertares duplicados no pueden reclamar simultáneamente una fila con lease activo. Java registra la creación después del commit y worker/API registran las etapas con `outboxId`, sin guardar contenido del mensaje ni destinatario en los logs. V6 registra el inicio lógico del envío en dispatch_started_at. El Human Takeover cancela y bloquea los outbox de IA, pero permite reclamar, autorizar y reintentar mensajes cuyo rol es `agent`; así el control humano no impide que los mensajes manuales lleguen al cliente. La autorización y el Human Takeover bloquean primero la conversación y luego la fila del outbox: si gana el takeover, las entradas pending y las sending aún no iniciadas de IA se cancelan y no pueden autorizarse; si gana la autorización, ese envío se considera en curso y el takeover no lo cancela. Una petición ya autorizada puede enviarse o quedar en curso tras el takeover porque PostgreSQL no puede coordinar de forma atómica una petición HTTP externa. El dashboard muestra el estado de entrega del outbox y conserva una clave idempotente por envío manual.

Los fallos de entrega se reintentan con esperas crecientes hasta un máximo de cinco intentos totales; las entradas agotadas pasan a failed en lugar de seguir en pending. Si un intento ya autorizado falla después de un takeover, se cancela en lugar de reintentarse. Un fallo del worker o del backend tras la autorización puede dejar el resultado ambiguo; la recuperación de lease puede provocar un envío repetido si el takeover no está activo. Si el takeover está activo antes de que el worker reporte el resultado, el envío expirado no se reintenta y puede quedar en sending para conciliación manual.

La petición de envío de texto de Evolution API 2.3.8 no acepta una clave de idempotencia del proveedor. Si Evolution acepta un envío pero el worker pierde la respuesta o falla antes de registrar la confirmación en OmniSupport, una recuperación posterior de lease puede enviar el mismo texto nuevamente. Por ello, el outbox ofrece entregas con semántica at-least-once (al menos una vez), no exactly-once en WhatsApp. V5 delimita la unicidad de mensajes entrantes por organización, canal, instancia de origen e ID externo del mensaje sin borrar mensajes históricos. Aplica V4–V6 mediante el proceso normal y autorizado de despliegue; la aplicación no ejecuta migraciones de producción durante este trabajo de integración.