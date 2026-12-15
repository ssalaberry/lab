# Cloud-Native Lab: Microservicios Java 21 + Envoy Sidecars en Kubernetes

Documento de referencia y estudio sobre la arquitectura, el flujo de comunicación entre servicios, el modelo de datos, el código fuente, las pruebas end-to-end y la operación del laboratorio `cloud-native-lab`.

## 1. Visión General de la Arquitectura

El laboratorio implementa dos microservicios desacoplados en **Java 21 + Spring Boot 3.4** dentro del namespace `lab` de Kubernetes, utilizando **Envoy Proxy** bajo el patrón **Sidecar** para desacoplar la lógica de red (enrutamiento, timeouts, reintentos y circuit breaking) del código de negocio:

* **`postgres`**: Instancia única de PostgreSQL con dos esquemas lógicos separados (`direcciones` y `clientes`) para evitar acoplamiento a nivel de base de datos (sin `JOIN` ni claves foráneas entre dominios).
* **`direcciones` (Inbound Sidecar)**: Microservicio encargado del CRUD de direcciones. Expone su API en el puerto `8080` dentro del Pod, mientras que su sidecar Envoy recibe tráfico entrante en el puerto `15006` (`0.0.0.0:15006`) y lo reenvía a `127.0.0.1:8080` (Admin en `:9901`).
* **`clientes` (Outbound Sidecar)**: Microservicio encargado del CRUD de clientes. Valida la existencia de `direccionId` consultando a `direcciones` a través de su propio sidecar Envoy local (`http://127.0.0.1:15001`), el cual enruta hacia `direcciones.lab.svc.cluster.local:15006` (Admin en `:9902`).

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
│   ├── sidecar-direcciones.yaml                 # Configuración Envoy Inbound (:15006 -> :8080, admin :9901)
│   └── sidecar-clientes.yaml                    # Configuración Envoy Outbound (:15001 -> direcciones:15006, admin :9902)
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

## 5. Configuración de los Sidecars Envoy

| Característica | Sidecar `direcciones` (Inbound) | Sidecar `clientes` (Outbound) |
| :--- | :--- | :--- |
| **Archivo** | `envoy/sidecar-direcciones.yaml` | `envoy/sidecar-clientes.yaml` |
| **Listener Address** | `0.0.0.0:15006` | `127.0.0.1:15001` |
| **Cluster Destino** | `127.0.0.1:8080` (`STATIC`) | `direcciones.lab.svc.cluster.local:15006` (`STRICT_DNS`) |
| **Puerto Admin** | `127.0.0.1:9901` | `127.0.0.1:9902` |
| **Resiliencia** | Timeout de ruta `3s` + Access Logs en stdout | Timeout `3s`, `retry_policy` (`5xx,connect-failure,reset`, 2 reintentos), `circuit_breakers` (20 conexiones/requests) |

## 6. Bitácora de Diagnóstico y Pruebas Reales Ejecutadas

### 6.1 Diagnóstico de despliegue en `containerd` (`desktop-control-plane`)

1. **Caché de `imageID` con `imagePullPolicy: Never`:**
   Al importar una imagen bajo el mismo tag (`lab/clientes:local`), `kubelet` conservaba el digest anterior (`sha256:134d6118...`). Se resolvió versionando explícitamente la imagen (`lab/clientes:v5`), importándola al namespace `k8s.io` de `containerd` y actualizando el Deployment con `kubectl -n lab set image deploy/clientes app=lab/clientes:v5`.
2. **Compilación de `ApiExceptionHandler.java`:**
   Se verificó la compilación local con `mvn -pl clientes -am package -DskipTests` asegurando el tipo genérico completo `ResponseEntity<Map<String, Object>>`.

### 6.2 Estado de Pods verificados en el namespace `lab`

```text
NAME                          READY   STATUS    RESTARTS   AGE   IP            NODE                    NOMINATED NODE   READINESS GATES
clientes-646f48bc79-tlr2t     2/2     Running   0          38m   10.244.0.11   desktop-control-plane   <none>           <none>
direcciones-b6d6c9477-mpw8m   2/2     Running   0          89m   10.244.0.7    desktop-control-plane   <none>           <none>
postgres-89b67b859-nq46d      1/1     Running   0          94m   10.244.0.6    desktop-control-plane   <none>           <none>
```

### 6.3 Responses HTTP reales capturadas

* **Caso A — Alta válida (`201 Created`, validación exitosa vía Envoy + persistencia en PostgreSQL):**

```http
HTTP/1.1 201 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:54:28 GMT

{"id":10,"nombre":"Lucia Gomez","email":"lucia.gomez.1797368068@example.com","telefono":"099222333","direccionId":1,"createdAt":"2026-12-15T20:54:28.860853045Z"}
```

* **Caso B — `direccionId` inexistente (`400 Bad Request`):**

```http
HTTP/1.1 400 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:54:28 GMT
Connection: close

{"message":"direccionId no existe: 999999","error":"Bad Request","status":400}
```

* **Caso C — Email duplicado (`409 Conflict`, manejo de `SQLState 23505` en `ApiExceptionHandler`):**

```http
HTTP/1.1 409 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:16:33 GMT

{"message":"Ya existe un cliente con ese email","error":"Conflict","status":409}
```

* **Caso D — Email duplicado previo al rollout de `lab/clientes:v5` (`500 Internal Server Error` por `BasicErrorController`):**

```http
HTTP/1.1 500 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:01:49 GMT
Connection: close

{"timestamp":"2026-12-15T20:01:49.988+00:00","status":500,"error":"Internal Server Error","path":"/api/clientes"}
```

## 7. Script de Verificación E2E y Métricas de Envoy (`run_lab_envoy_metrics.py`)

El siguiente script en Python ejecuta tráfico real (`201 Created`, `400 Bad Request` y `409 Conflict`), detecta dinámicamente los puertos de administración de los sidecars Envoy (`9902` en `clientes` y `9901` en `direcciones`), extrae las métricas de Prometheus (`/stats/prometheus`) y la salud de los *clusters* (`/clusters`), y guarda el reporte en `/tmp/lab_envoy_metrics.log`:

```python
import json
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

LOG_PATH = Path("/tmp/lab_envoy_metrics.log")
NAMESPACE = "lab"
BASE_URL = "http://localhost:8081"


def run_cmd(args: list[str], timeout: int = 20) -> tuple[int, str, str]:
    proc = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    return proc.returncode, proc.stdout, proc.stderr


def detect_envoy_admin_port(pod_name: str, default_port: int) -> int:
    rc, out, _ = run_cmd([
        "kubectl", "-n", NAMESPACE, "get", "pod", pod_name,
        "-o", "jsonpath={.spec.containers[?(@.name=='envoy')].ports[*].containerPort}"
    ])
    if rc == 0 and out.strip():
        ports = [int(p) for p in out.strip().split() if p.isdigit()]
        for candidate in (default_port, 9902, 9901, 9900, 15000):
            if candidate in ports:
                return candidate
    return default_port


def http_post_json(url: str, payload: dict) -> str:
    rc, out, err = run_cmd([
        "curl", "-i", "-s", "-X", "POST", url,
        "-H", "Content-Type: application/json",
        "-d", json.dumps(payload),
    ])
    return out if rc == 0 else f"CURL_ERROR (rc={rc}): {err}\n{out}"


def collect_envoy_metrics(pod_name: str, local_port: int, admin_port: int) -> str:
    pf = subprocess.Popen(
        ["kubectl", "-n", NAMESPACE, "port-forward", pod_name, f"{local_port}:{admin_port}"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    try:
        time.sleep(1.5)
        rc, stats_out, err = run_cmd(
            ["curl", "-s", f"http://localhost:{local_port}/stats/prometheus"],
            timeout=10,
        )
        if rc != 0 or not stats_out.strip():
            return f"STATS_ERROR (port={admin_port}, rc={rc}): {err}\n{stats_out}"

        keywords = (
            "envoy_cluster_upstream_rq_total",
            "envoy_cluster_upstream_rq_xx",
            "envoy_cluster_upstream_rq_pending_active",
            "envoy_cluster_circuit_breakers",
            "envoy_http_downstream_rq_total",
            "envoy_http_downstream_rq_xx",
        )
        filtered = [
            line for line in stats_out.splitlines()
            if not line.startswith("#") and any(k in line for k in keywords)
        ]

        _, clusters_out, _ = run_cmd(
            ["curl", "-s", f"http://localhost:{local_port}/clusters"],
            timeout=10,
        )
        cluster_health = [
            line for line in clusters_out.splitlines()
            if any(tag in line for tag in ("::health_flags::", "::rq_total::", "::rq_error::", "::cx_active::"))
        ]

        block = [f"[Admin port detectado: {admin_port}]"]
        block.append("--- Prometheus metrics ---")
        block.extend(filtered[:40] if filtered else ["(Sin métricas coincidentes)"])
        if cluster_health:
            block.append("\n--- Upstream clusters health & counters ---")
            block.extend(cluster_health[:30])
        return "\n".join(block)
    finally:
        pf.terminate()
        try:
            pf.wait(timeout=3)
        except subprocess.TimeoutExpired:
            pf.kill()


def main() -> None:
    sections: list[str] = [
        f"=== CLOUD-NATIVE-LAB ENVOY & E2E METRICS ({datetime.now(timezone.utc).isoformat()}) ==="
    ]

    _, pod_cli, _ = run_cmd([
        "kubectl", "-n", NAMESPACE, "get", "pod", "-l", "app=clientes",
        "-o", "jsonpath={.items[0].metadata.name}"
    ])
    _, pod_dir, _ = run_cmd([
        "kubectl", "-n", NAMESPACE, "get", "pod", "-l", "app=direcciones",
        "-o", "jsonpath={.items[0].metadata.name}"
    ])
    pod_cli = pod_cli.strip()
    pod_dir = pod_dir.strip()

    ts = int(time.time())
    sections.append("--- 1. TRAFFIC GENERATION (201, 400, 409) ---")
    sections.append(http_post_json(f"{BASE_URL}/api/clientes", {
        "nombre": "Lucia Gomez",
        "email": f"lucia.metrics.{ts}@example.com",
        "telefono": "099222333",
        "direccionId": 1,
    }))
    sections.append(http_post_json(f"{BASE_URL}/api/clientes", {
        "nombre": "Carlos Ruiz",
        "email": f"carlos.metrics.{ts}@example.com",
        "telefono": "099444555",
        "direccionId": 999999,
    }))
    sections.append(http_post_json(f"{BASE_URL}/api/clientes", {
        "nombre": "Ana Perez",
        "email": "ana.perez@example.com",
        "telefono": "099123456",
        "direccionId": 1,
    }))

    if pod_cli:
        port_cli = detect_envoy_admin_port(pod_cli, 9902)
        sections.append(
            f"--- 2. ENVOY METRICS: clientes ({pod_cli}) ---\n"
            + collect_envoy_metrics(pod_cli, 19902, port_cli)
        )

    if pod_dir:
        port_dir = detect_envoy_admin_port(pod_dir, 9901)
        sections.append(
            f"--- 3. ENVOY METRICS: direcciones ({pod_dir}) ---\n"
            + collect_envoy_metrics(pod_dir, 19901, port_dir)
        )

    report = "\n\n".join(sections) + "\n"
    LOG_PATH.write_text(report, encoding="utf-8")
    print(report)
    print(f"Log guardado en: {LOG_PATH}")


if __name__ == "__main__":
    main()
```

### 7.1 Salida real capturada en `/tmp/lab_envoy_metrics.log`

El siguiente log demuestra el funcionamiento extremo a extremo:
* En `clientes` (`admin :9902`), el listener `outbound_direcciones` y el cluster `direcciones_service` (`10.96.104.89:15006`) registran **8 requests totales** (`5` respuestas `2xx`, `3` respuestas `4xx`, `0` errores `5xx` y todos los *circuit breakers* cerrados en `0`).
* En `direcciones` (`admin :9901`), el listener `inbound_direcciones` y el cluster local `direcciones_app` (`127.0.0.1:8080`) registran **21 requests totales** (`16` respuestas `2xx`, `5` respuestas `4xx`, `0` errores `5xx` y estado `healthy`).

```text
=== CLOUD-NATIVE-LAB ENVOY & E2E METRICS (2026-12-15T20:59:59.573407+00:00) ===

--- 1. TRAFFIC GENERATION (201, 400, 409) ---

HTTP/1.1 201 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:59:59 GMT

{"id":11,"nombre":"Lucia Gomez","email":"lucia.metrics.1797368399@example.com","telefono":"099222333","direccionId":1,"createdAt":"2026-12-15T20:59:59.687595171Z"}

HTTP/1.1 400 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:59:59 GMT
Connection: close

{"message":"direccionId no existe: 999999","error":"Bad Request","status":400}

HTTP/1.1 409 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Tue, 15 Dec 2026 20:59:59 GMT

{"message":"Ya existe un cliente con ese email","error":"Conflict","status":409}

--- 2. ENVOY METRICS: clientes (clientes-646f48bc79-tlr2t) ---
[Admin port detectado: 9902]
--- Prometheus metrics ---
envoy_cluster_upstream_rq_total{envoy_cluster_name="direcciones_service"} 8
envoy_cluster_upstream_rq_xx{envoy_response_code_class="2",envoy_cluster_name="direcciones_service"} 5
envoy_cluster_upstream_rq_xx{envoy_response_code_class="4",envoy_cluster_name="direcciones_service"} 3
envoy_http_downstream_rq_total{envoy_http_conn_manager_prefix="admin"} 1
envoy_http_downstream_rq_total{envoy_http_conn_manager_prefix="outbound_direcciones"} 8
envoy_http_downstream_rq_xx{envoy_response_code_class="1",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="2",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="3",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="4",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="5",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="1",envoy_http_conn_manager_prefix="outbound_direcciones"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="2",envoy_http_conn_manager_prefix="outbound_direcciones"} 5
envoy_http_downstream_rq_xx{envoy_response_code_class="3",envoy_http_conn_manager_prefix="outbound_direcciones"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="4",envoy_http_conn_manager_prefix="outbound_direcciones"} 3
envoy_http_downstream_rq_xx{envoy_response_code_class="5",envoy_http_conn_manager_prefix="outbound_direcciones"} 0
envoy_cluster_circuit_breakers_default_cx_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_default_cx_pool_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_default_rq_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_default_rq_pending_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_default_rq_retry_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_high_cx_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_high_cx_pool_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_high_rq_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_high_rq_pending_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_circuit_breakers_high_rq_retry_open{envoy_cluster_name="direcciones_service"} 0
envoy_cluster_upstream_rq_pending_active{envoy_cluster_name="direcciones_service"} 0

--- Upstream clusters health & counters ---
direcciones_service::10.96.104.89:15006::cx_active::4
direcciones_service::10.96.104.89:15006::rq_error::0
direcciones_service::10.96.104.89:15006::rq_total::8
direcciones_service::10.96.104.89:15006::health_flags::healthy

--- 3. ENVOY METRICS: direcciones (direcciones-b6d6c9477-mpw8m) ---
[Admin port detectado: 9901]
--- Prometheus metrics ---
envoy_cluster_upstream_rq_total{envoy_cluster_name="direcciones_app"} 21
envoy_cluster_upstream_rq_xx{envoy_response_code_class="2",envoy_cluster_name="direcciones_app"} 16
envoy_cluster_upstream_rq_xx{envoy_response_code_class="4",envoy_cluster_name="direcciones_app"} 5
envoy_http_downstream_rq_total{envoy_http_conn_manager_prefix="admin"} 2
envoy_http_downstream_rq_total{envoy_http_conn_manager_prefix="inbound_direcciones"} 21
envoy_http_downstream_rq_xx{envoy_response_code_class="1",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="2",envoy_http_conn_manager_prefix="admin"} 1
envoy_http_downstream_rq_xx{envoy_response_code_class="3",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="4",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="5",envoy_http_conn_manager_prefix="admin"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="1",envoy_http_conn_manager_prefix="inbound_direcciones"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="2",envoy_http_conn_manager_prefix="inbound_direcciones"} 16
envoy_http_downstream_rq_xx{envoy_response_code_class="3",envoy_http_conn_manager_prefix="inbound_direcciones"} 0
envoy_http_downstream_rq_xx{envoy_response_code_class="4",envoy_http_conn_manager_prefix="inbound_direcciones"} 5
envoy_http_downstream_rq_xx{envoy_response_code_class="5",envoy_http_conn_manager_prefix="inbound_direcciones"} 0
envoy_cluster_circuit_breakers_default_cx_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_default_cx_pool_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_default_rq_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_default_rq_pending_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_default_rq_retry_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_high_cx_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_high_cx_pool_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_high_rq_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_high_rq_pending_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_circuit_breakers_high_rq_retry_open{envoy_cluster_name="direcciones_app"} 0
envoy_cluster_upstream_rq_pending_active{envoy_cluster_name="direcciones_app"} 0

--- Upstream clusters health & counters ---
direcciones_app::127.0.0.1:8080::cx_active::1
direcciones_app::127.0.0.1:8080::rq_error::0
direcciones_app::127.0.0.1:8080::rq_total::21
direcciones_app::127.0.0.1:8080::health_flags::healthy
```

## 8. Guía Rápida de Operación y Despliegue

### Construcción e Importación de Imágenes en Kubernetes Local (`containerd`)

```bash
# Construir imagen con tag versionado
docker build -f clientes/Dockerfile -t lab/clientes:v5 .

# Importar imagen al runtime containerd del nodo
docker save lab/clientes:v5 | docker exec -i desktop-control-plane ctr -n k8s.io images import -

# Actualizar imagen en el Deployment y verificar rollout
kubectl -n lab set image deploy/clientes app=lab/clientes:v5
kubectl -n lab rollout status deploy/clientes
```

### Guardar Documentación en Git

```bash
git add ARQUITECTURA_Y_GUIA_ESTUDIO.md
git commit -m "docs: include envoy metrics python script and real prometheus log in ARQUITECTURA_Y_GUIA_ESTUDIO.md"
git status
```