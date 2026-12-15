# Cloud-Native Lab: Microservicios Java 21 + Envoy Sidecars en Kubernetes

Documento de referencia y estudio sobre la arquitectura, el flujo de comunicación entre servicios, el modelo de datos, el código fuente y la operación del laboratorio `cloud-native-lab`.

---

## 1. Visión General de la Arquitectura

El laboratorio implementa dos microservicios desacoplados en **Java 21 + Spring Boot 3.4** dentro del namespace `lab` de Kubernetes, utilizando **Envoy Proxy** bajo el patrón **Sidecar** para desacoplar la lógica de red (enrutamiento, timeouts, reintentos y circuit breaking) del código de negocio:

* **`postgres`**: Instancia única de PostgreSQL con dos esquemas lógicos separados (`direcciones` y `clientes`) para evitar acoplamiento a nivel de base de datos (sin `JOIN` ni claves foráneas entre dominios).
* **`direcciones` (Inbound Sidecar)**: Microservicio encargado del CRUD de direcciones. Expone su API en el puerto `8080` dentro del Pod, mientras que su sidecar Envoy recibe tráfico entrante en el puerto `15006` (`0.0.0.0:15006`) y lo reenvía a `127.0.0.1:8080`.
* **`clientes` (Outbound Sidecar)**: Microservicio encargado del CRUD de clientes. Valida la existencia de `direccionId` consultando a `direcciones` a través de su propio sidecar Envoy local (`http://127.0.0.1:15001`), el cual enruta hacia `direcciones.lab.svc.cluster.local:15006`.

### Diagrama de Topología y Puertos en Kubernetes

```mermaid
flowchart TB
    Client(["Cliente Externo / curl / port-forward"])

    subgraph K8s["Cluster Kubernetes (Namespace: lab)"]
        direction TB

        subgraph SvcCli["Service: clientes (:8081)"]
        end

        subgraph PodCli["Pod: clientes"]
            direction LR
            AppCli["Contenedor: app<br/>Spring Boot :8081"]
            EnvoyCli["Contenedor: envoy (Outbound)<br/>Listener 127.0.0.1:15001<br/>Admin :9902"]
            AppCli -->|"GET /api/direcciones/{id}<br/>http://127.0.0.1:15001"| EnvoyCli
        end

        subgraph SvcDir["Service: direcciones (:8080, :15006)"]
        end

        subgraph PodDir["Pod: direcciones"]
            direction LR
            EnvoyDir["Contenedor: envoy (Inbound)<br/>Listener 0.0.0.0:15006<br/>Admin :9901"]
            AppDir["Contenedor: app<br/>Spring Boot :8080"]
            EnvoyDir -->|"Proxy HTTP<br/>127.0.0.1:8080"| AppDir
        end

        subgraph PodPG["Pod: postgres (:5432)"]
            DB[("PostgreSQL: lab<br/>Schema: direcciones<br/>Schema: clientes")]
        end

        Client -->|"HTTP :8081"| SvcCli --> AppCli
        EnvoyCli -->|"TCP :15006<br/>direcciones.lab.svc.cluster.local"| SvcDir --> EnvoyDir
        AppCli -->|"JDBC (schema=clientes)"| DB
        AppDir -->|"JDBC (schema=direcciones)"| DB
    end
```

---

## 2. Flujo de Interacción End-to-End (Secuencia)

Cuando se solicita crear un cliente (`POST /api/clientes`) con un `direccionId` asociado, ocurren los siguientes pasos:

1. **Validación de entrada (`@Valid`)**: Spring Boot verifica restricciones básicas del payload (`nombre`, `email` válido, longitudes).
2. **Validación cruzada vía Envoy Outbound**: Si `direccionId != null`, `ClienteController` realiza un `GET /api/direcciones/{id}` contra `http://127.0.0.1:15001`.
3. **Salto entre Sidecars**:
   * El **Envoy Outbound** de `clientes` aplica políticas de timeout (`3s`), reintentos (`5xx,connect-failure,reset`) y circuit breaking (`max_connections: 20`, `max_requests: 20`), resolviendo `direcciones.lab.svc.cluster.local:15006` por `STRICT_DNS`.
   * El **Envoy Inbound** de `direcciones` recibe la petición en `0.0.0.0:15006`, registra access logs y estadísticas, y la entrega por loopback (`127.0.0.1:8080`) a la aplicación `direcciones`.
4. **Resolución de escenarios**:
   * **Dirección existente (`200 OK`)**: `clientes` persiste el registro en `clientes.cliente` y devuelve `201 Created`.
   * **Dirección inexistente (`404 Not Found`)**: `clientes` captura `HttpClientErrorException.NotFound` y responde `400 Bad Request` (`direccionId no existe`).
   * **Email duplicado (`SQLState 23505`)**: PostgreSQL rechaza la inserción por violación de índice único (`cliente_email_uk`) y `ApiExceptionHandler` responde `409 Conflict`.
   * **Fallo/indisponibilidad de `direcciones`**: `clientes` captura `RestClientException` y responde `503 Service Unavailable`.

### Diagrama de Secuencia (`POST /api/clientes`)

```mermaid
sequenceDiagram
    autonumber
    actor User as Cliente HTTP
    participant CliApp as clientes (app :8081)
    participant CliEnvoy as clientes (envoy :15001)
    participant DirEnvoy as direcciones (envoy :15006)
    participant DirApp as direcciones (app :8080)
    participant PG as PostgreSQL (lab)

    User->>CliApp: POST /api/clientes {nombre, email, direccionId: 1}
    CliApp->>CliEnvoy: GET http://127.0.0.1:15001/api/direcciones/1
    CliEnvoy->>DirEnvoy: GET direcciones.lab.svc.cluster.local:15006/api/direcciones/1
    DirEnvoy->>DirApp: GET http://127.0.0.1:8080/api/direcciones/1
    DirApp->>PG: SELECT * FROM direcciones.direccion WHERE id = 1
    PG-->>DirApp: Fila encontrada
    DirApp-->>DirEnvoy: 200 OK (JSON Dirección)
    DirEnvoy-->>CliEnvoy: 200 OK
    CliEnvoy-->>CliApp: 200 OK

    CliApp->>PG: INSERT INTO clientes.cliente (...)
    alt Email nuevo
        PG-->>CliApp: OK (id generado)
        CliApp-->>User: 201 Created (JSON Cliente)
    else Email duplicado (SQLState 23505)
        PG-->>CliApp: PSQLException (unique_violation)
        CliApp-->>User: 409 Conflict ("Ya existe un cliente con ese email")
    end
```

---

## 3. Modelo de Datos (Aislamiento por Esquemas)

Aunque ambos microservicios comparten la instancia `postgres` en el laboratorio por simplicidad operativa, están lógicamente aislados mediante esquemas de PostgreSQL y propiedades de Hibernate (`default_schema` + `ddl-auto: validate`):

```mermaid
erDiagram
    DIRECCIONES_DIRECCION {
        bigint id PK
        varchar calle
        varchar numero
        varchar ciudad
        varchar codigo_postal
        timestamptz created_at
    }

    CLIENTES_CLIENTE {
        bigint id PK
        varchar nombre
        varchar email UK "Índice único (cliente_email_uk)"
        varchar telefono
        bigint direccion_id "Referencia lógica (sin FK física)"
        timestamptz created_at
    }

    DIRECCIONES_DIRECCION ||..o{ CLIENTES_CLIENTE : "validado vía HTTP/Envoy"
```

* **Por qué no hay clave foránea (`FOREIGN KEY`) física**: En una arquitectura de microservicios real, cada servicio es dueño exclusivo de su base de datos/esquema. Si `clientes` tuviera una FK hacia `direcciones.direccion`, ambos servicios quedarían acoplados al mismo motor de base de datos y no podrían escalar o migrar de motor de forma independiente. La integridad referencial se garantiza a nivel de aplicación mediante la llamada síncrona vía Envoy.

---

## 4. Estructura del Proyecto y Código Clave

```text
cloud-native-lab/
├── pom.xml                                      # POM padre (Java 21, Spring Boot 3.4.13)
├── direcciones/
│   ├── Dockerfile                               # Build multi-stage (Maven -> Temurin 21 JRE Alpine)
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/lab/direcciones/...         # Entidad, Repositorio y Controller REST (:8080)
│       └── resources/application.yml
├── clientes/
│   ├── Dockerfile                               # Build multi-stage (Maven -> Temurin 21 JRE Alpine)
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/lab/clientes/
│       │   ├── ClientesApplication.java         # Configuración del bean RestClient con timeouts
│       │   ├── Cliente.java                     # Entidad JPA mapeada a clientes.cliente
│       │   ├── ClienteRepository.java           # JpaRepository<Cliente, Long>
│       │   ├── ClienteController.java           # Endpoints CRUD + validación remota de direccionId
│       │   └── ApiExceptionHandler.java         # Mapeo centralizado de 409 Conflict y errores HTTP
│       └── resources/application.yml
├── envoy/
│   ├── sidecar-direcciones.yaml                 # Configuración Envoy Inbound (:15006 -> :8080)
│   └── sidecar-clientes.yaml                    # Configuración Envoy Outbound (:15001 -> direcciones:15006)
└── k8s/
    ├── kustomization.yaml                       # Orquestación Kustomize y ConfigMapGenerators
    ├── namespace.yaml                           # Namespace: lab
    ├── postgres/                                # Secret, PVC, Deployment, Service e init.sql
    ├── direcciones/                             # Deployment (app + envoy), Service y config sidecar
    └── clientes/                                # Deployment (app + envoy), Service y config sidecar
```

### Detalle de las piezas clave en `clientes`

#### A. Cliente HTTP con Timeouts (`ClientesApplication.java`)
Se configura un `RestClient` apuntando por defecto a `http://127.0.0.1:15001` (el listener local de Envoy) con timeouts explícitos en el cliente (`1s` conexión, `3s` lectura) para evitar hilos bloqueados si el upstream se degrada:

```java
@Bean
RestClient direccionesRestClient(@Value("${direcciones.base-url}") String baseUrl) {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(Duration.ofSeconds(1));
    factory.setReadTimeout(Duration.ofSeconds(3));
    return RestClient.builder()
            .baseUrl(baseUrl)
            .requestFactory(factory)
            .build();
}
```

#### B. Validación Desacoplada (`ClienteController.java`)
Antes de persistir en `create` o `update`, se verifica `direccionId` contra Envoy:

```java
private void validarDireccionSiExiste(Long direccionId) {
    if (direccionId == null) {
        return;
    }
    try {
        direccionesRestClient.get()
                .uri("/api/direcciones/{id}", direccionId)
                .retrieve()
                .toBodilessEntity();
    } catch (HttpClientErrorException.NotFound ex) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "direccionId no existe: " + direccionId);
    } catch (RestClientException ex) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No se pudo validar direccionId contra direcciones", ex);
    }
}
```

#### C. Manejo de Errores y `409 Conflict` (`ApiExceptionHandler.java`)
Dado que Hibernate y el driver JDBC de PostgreSQL envuelven las violaciones de restricción única (`SQLState 23505`) en distintas capas de excepción (`DataIntegrityViolationException`, `ConstraintViolationException`, `PSQLException`), `ApiExceptionHandler` recorre la cadena completa de causas (`getCause()`) para garantizar una respuesta semántica limpia:

```java
private boolean isUniqueViolation(Throwable throwable) {
    Throwable current = throwable;
    while (current != null) {
        if (current instanceof DataIntegrityViolationException
                || current instanceof ConstraintViolationException) {
            return true;
        }
        if (current instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
            return true;
        }
        current = current.getCause();
    }
    return false;
}
```

---

## 5. Configuración de los Sidecars Envoy

| Característica | Sidecar `direcciones` (Inbound) | Sidecar `clientes` (Outbound) |
| :--- | :--- | :--- |
| **Archivo** | `envoy/sidecar-direcciones.yaml` | `envoy/sidecar-clientes.yaml` |
| **Listener Address** | `0.0.0.0:15006` | `127.0.0.1:15001` |
| **Cluster Destino** | `127.0.0.1:8080` (`STATIC`) | `direcciones.lab.svc.cluster.local:15006` (`STRICT_DNS`) |
| **Puerto Admin** | `127.0.0.1:9901` | `127.0.0.1:9902` |
| **Resiliencia** | Timeout de ruta `3s` + Access Logs en stdout | Timeout `3s`, `retry_policy` (`5xx,connect-failure,reset`, 2 reintentos), `circuit_breakers` (20 conexiones/requests) |

---

## 6. Guía Rápida de Operación y Verificación

### Construcción e Importación de Imágenes en Kubernetes Local (`containerd`)
Como el clúster utiliza `imagePullPolicy: Never` con imágenes locales, cada actualización requiere exportar la imagen Docker e importarla en el namespace `k8s.io` de `containerd`:

```bash
# Construir imagen con tag versionado
docker build -f clientes/Dockerfile -t lab/clientes:v5 .

# Importar imagen al runtime containerd del nodo
docker save lab/clientes:v5 | docker exec -i desktop-control-plane ctr -n k8s.io images import -

# Actualizar imagen en el Deployment y verificar rollout
kubectl -n lab set image deploy/clientes app=lab/clientes:v5
kubectl -n lab rollout status deploy/clientes
```

### Pruebas Funcionales y Observabilidad

```bash
# 1. Exponer servicio clientes localmente
kubectl -n lab port-forward svc/clientes 8081:8081

# 2. Crear cliente válido (direccionId = 1 -> 201 Created)
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Ana Pérez","email":"ana.perez@example.com","telefono":"099123456","direccionId":1}'

# 3. Intentar duplicar email (409 Conflict)
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Ana Pérez","email":"ana.perez@example.com","telefono":"099123456","direccionId":1}'

# 4. Intentar crear cliente con dirección inexistente (400 Bad Request)
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Juan Inválido","email":"juan.inv@example.com","telefono":"099000111","direccionId":9999}'

# 5. Inspeccionar métricas y logs del sidecar Envoy outbound
kubectl -n lab logs deploy/clientes -c envoy --tail=20
kubectl -n lab port-forward deploy/clientes 9902:9902
# En otra terminal: curl -s http://localhost:9902/stats | grep direcciones_service
```