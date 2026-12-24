<div align="center">

# SMFI · Sistema Móvil de Fiscalización Integral

App Android que reemplaza los formularios en papel de la fiscalización pesquera.<br>
Funciona sin señal: guarda todo en el teléfono y lo sincroniza con su propio backend al recuperar la conexión.

![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack_Compose-4285F4?logo=jetpackcompose&logoColor=white)
![Ktor](https://img.shields.io/badge/Ktor-087CFA?logo=ktor&logoColor=white)
![MariaDB](https://img.shields.io/badge/MariaDB-003545?logo=mariadb&logoColor=white)

**[Cómo se ve](#cómo-se-ve)** · **[Qué hace](#qué-hace)** · **[Cómo funciona](#cómo-funciona)** · **[Cómo ejecutarlo](#cómo-ejecutarlo)** · **[Créditos](#créditos)**

</div>

> Proyecto académico. No es un producto oficial de ninguna institución y sus datos de demostración son ficticios.

## Cómo se ve

<table>
<tr>
<td width="33%"><img src="imagenes/acceso.png" alt="Pantalla de acceso con usuario, contraseña y la opción de mantener la sesión iniciada" width="100%"><br><b>Acceso.</b> Cuentas propias y tres roles.</td>
<td width="33%"><img src="imagenes/inicio-sin-senal.png" alt="Inicio sin conexión: el aviso dice que todo queda guardado en el equipo y cada borrador muestra su avance" width="100%"><br><b>Sin señal.</b> El trabajo sigue y cada borrador muestra su avance.</td>
<td width="33%"><img src="imagenes/mapa.png" alt="Paso «Dónde» del formulario, con un mapa sin conexión, las coordenadas y el lugar sugerido" width="100%"><br><b>Mapa.</b> Funciona sin conexión y sugiere el lugar conocido más cercano.</td>
</tr>
<tr>
<td width="33%"><img src="imagenes/especies.png" alt="Selector de especies con foto, nombre común y nombre científico, con dos especies elegidas" width="100%"><br><b>Especies.</b> Guía con foto para elegir o consultar en terreno.</td>
<td width="33%"><img src="imagenes/firma.png" alt="Cierre de la inspección con la firma en pantalla y la opción de crear una citación" width="100%"><br><b>Firma.</b> Se firma en pantalla y desde ahí se crea la citación.</td>
<td width="33%"><img src="imagenes/registros.png" alt="Lista de registros del día, cada uno con su folio y la etiqueta «Sincronizado»" width="100%"><br><b>Registros.</b> Cada uno indica si ya llegó al servidor.</td>
</tr>
</table>

## Qué hace

En terreno se anota en papel y después se vuelve a escribir todo en la oficina. SMFI junta los dos pasos en uno.

- **Registros en terreno:** inspecciones, cometidos, desembarques, capturas y citaciones, con fotos y firma en pantalla.
- **Trabajo sin conexión:** folios reservados en el teléfono, mapa de la costa de Tarapacá, guía de 15 especies con foto y vedas.
- **OCR en el dispositivo:** lee formularios en papel y pide revisar el texto antes de guardarlo.
- **Reportes:** exportación a PDF y CSV.
- **Administración:** catálogos de especies y vedas con historial de versiones, tres roles y consulta de la auditoría.

## Cómo funciona

```mermaid
flowchart TB
    subgraph telefono [App Android]
        direction LR
        UI[Formularios<br>en Compose] --> ROOM[(Room<br>datos sensibles cifrados)]
        CAM[CameraX y<br>OCR con ML Kit] --> ROOM
        ROOM --> COLA[Cola de<br>sincronización]
    end
    subgraph servidor [Backend]
        direction LR
        API[API REST<br>en Ktor] --> DB[(MariaDB<br>23 migraciones Flyway)]
        API --> AUD[Auditoría<br>encadenada por hash]
    end
    telefono -- lotes de hasta 50 cambios --> servidor
    servidor -- recibos, folios y catálogos --> telefono
```

La sincronización sigue cuatro reglas:

- **Nada se duplica.** Cada cambio lleva su propio identificador. Si el teléfono lo reenvía, el servidor devuelve el mismo recibo y no lo aplica otra vez.
- **Nadie pisa el trabajo de otro.** Cada cambio indica qué versión editó. Si el servidor tiene una más nueva, avisa del conflicto y la app ayuda a combinar los datos.
- **Las fotos se reanudan.** Viajan en fragmentos, cada uno con su SHA-256, y siguen desde donde quedaron.
- **Todo deja rastro.** Cada evento de auditoría guarda el hash del anterior, así que alterar uno rompe la cadena.

Las contraseñas se guardan con Argon2id y los permisos se validan siempre en el servidor. Sin conexión, la app se desbloquea con un código de 5 dígitos o con biometría, solo mientras la sesión siga vigente.

| Parte | Tecnologías |
|---|---|
| App | Kotlin, Jetpack Compose, Material 3, Room, CameraX, ML Kit, MapLibre |
| Backend | Kotlin, Ktor, MariaDB, Flyway, HikariCP, Argon2id |
| Pruebas | JUnit, Robolectric y H2: 262 de backend y 130 unitarias de Android |

## Cómo ejecutarlo

Necesitas JDK 21 o superior, el SDK de Android (plataforma 37) y MariaDB 10.11 o superior. Los comandos son para PowerShell, desde la raíz del repositorio.

1. Cambia las dos contraseñas de ejemplo en [`docs/mariadb-setup.sql`](docs/mariadb-setup.sql) y ejecuta el script como administrador de MariaDB. Crea la base y sus dos cuentas.

2. Define las variables y crea las cuentas. Las migraciones se aplican solas:

   ```powershell
   $env:SMFI_DB_PASSWORD = "contraseña de smfi_app"
   $env:SMFI_DB_MIGRATION_PASSWORD = "contraseña de smfi_migrator"
   $env:SMFI_NEW_USER_PASSWORD = "contraseña de las cuentas nuevas, mínimo 12 caracteres"
   .\gradlew.bat :backend:run --args="create-user admin 'Administrador SMFI' ADMINISTRADOR"
   .\gradlew.bat :backend:run --args="create-user demo 'Fiscalizador Demo' FISCALIZADOR"
   .\gradlew.bat :backend:run --args="importar-especies admin"
   ```

   Para cifrar las citaciones con una clave propia, define también `SMFI_CITATION_KEY` (32 bytes en Base64).

3. Levanta el backend, que queda en el puerto 8080:

   ```powershell
   .\gradlew.bat :backend:run
   ```

4. Instala la app en un emulador. En un teléfono, agrega antes `smfi.api.url=http://IP-DE-TU-PC:8080` a `local.properties`:

   ```powershell
   .\gradlew.bat :app:installDebug
   ```

   Entra con la cuenta `demo`. Para verla con registros de ejemplo, toca «Cargar datos de demostración» en la pestaña Más.

Para correr las pruebas:

```powershell
.\gradlew.bat :backend:test :app:testDebugUnitTest
```

## Créditos

- **Fotos de especies:** autores de iNaturalist con licencias Creative Commons, varias de ellas solo para uso no comercial. El detalle está en [`creditos.csv`](app/src/main/assets/especies/creditos.csv).
- **Mapa:** © colaboradores de OpenStreetMap (ODbL), en un recorte de Protomaps.
- **Tipografía del mapa:** Noto Sans (SIL Open Font License).
