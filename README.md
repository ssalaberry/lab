# Cloud-Native Lab: Microservicios Java 21 + Envoy Sidecars en Kubernetes

Laboratorio práctico de arquitectura **Cloud-Native** implementado con **Java 21**, **Spring Boot 3.4**, **PostgreSQL** y **Envoy Proxy** desplegados sobre **Kubernetes** (`namespace: lab`), aplicando el patrón **Sidecar** para desacoplar resiliencia, enrutamiento y observabilidad de red del código de negocio.

> Para el análisis profundo de arquitectura, diagramas de secuencia/ER, explicación del código fuente, bitácora de troubleshooting y métricas reales de Prometheus, consultar **[`../../Downloads/ARQUITECTURA_Y_GUIA_ESTUDIO.md`](../../Downloads/ARQUITECTURA_Y_GUIA_ESTUDIO.md)**.

---

## Arquitectura General

```mermaid
flowchart LR
    Client(["Cliente HTTP / curl<br/>(:8081 port-forward)"]) --> AppCli["clientes (app :8081)<br/>Spring Boot 3.4 / Java 21"]
    AppCli -->|"GET /api/direcciones/{id}<br/>127.0.0.1:15001"| EnvoyCli["Envoy Outbound<br/>(clientes admin :9902)"]
    EnvoyCli -->|"TCP :15006<br/>direcciones.lab.svc.cluster.local"| EnvoyDir["Envoy Inbound<br/>(direcciones admin :9901)"]
    EnvoyDir -->|"127.0.0.1:8080"| AppDir["direcciones (app :8080)<br/>Spring Boot 3.4 / Java 21"]
    AppCli -->|"JDBC (schema: clientes)"| PG[("PostgreSQL :5432<br/>DB: lab")]
    AppDir -->|"JDBC (schema: direcciones)"| PG
```

### Componentes principales

* **`clientes` (`:8081` + Envoy Outbound `:15001`, Admin `:9902`)**: Gestión CRUD de clientes. Valida la existencia de `direccionId` de forma desacoplada a través de su sidecar Envoy local y traduce violaciones de unicidad en PostgreSQL (`SQLState 23505`) a `409 Conflict` mediante `ApiExceptionHandler`.
* **`direcciones` (`:8080` + Envoy Inbound `:15006`, Admin `:9901`)**: Gestión CRUD de direcciones. Recibe todo el tráfico entrante a través de su proxy Envoy en `:15006` con *access logs* y métricas Prometheus habilitadas.
* **`postgres` (`:5432`)**: Base de datos `lab` con aislamiento lógico por esquemas (`clientes` y `direcciones`) y sin claves foráneas entre dominios.

---

## Estructura del Repositorio

```text
cloud-native-lab/
├── pom.xml                          # POM padre multi-módulo (Java 21, Spring Boot 3.4.13)
├── clientes/                        # Microservicio de clientes (app :8081)
├── direcciones/                     # Microservicio de direcciones (app :8080)
├── envoy/
│   ├── sidecar-clientes.yaml        # Envoy outbound (:15001 -> direcciones:15006, admin :9902)
│   └── sidecar-direcciones.yaml     # Envoy inbound (:15006 -> :8080, admin :9901)
├── k8s/                             # Manifiestos Kubernetes + Kustomize (namespace: lab)
├── ARQUITECTURA_Y_GUIA_ESTUDIO.md   # Guía técnica detallada, diagramas y métricas reales
└── README.md                        # Resumen ejecutivo y guía rápida de ejecución
```

---

## Despliegue y Operación Rápida

### 1. Construir e importar imágenes en Kubernetes local (`containerd`)

```bash
# Construir imágenes versionadas
docker build -f direcciones/Dockerfile -t lab/direcciones:v1 .
docker build -f clientes/Dockerfile -t lab/clientes:v5 .

# Importar al namespace k8s.io de containerd (ej. desktop-control-plane)
docker save lab/direcciones:v1 | docker exec -i desktop-control-plane ctr -n k8s.io images import -
docker save lab/clientes:v5 | docker exec -i desktop-control-plane ctr -n k8s.io images import -
```

### 2. Aplicar manifiestos y verificar estado de los Pods

```bash
kubectl apply -k k8s/
kubectl -n lab get pods -o wide
```

Todos los pods de microservicios deben levantar con `2/2 Running` (contenedor `app` + sidecar `envoy`).

---

## Pruebas End-to-End (`POST /api/clientes`)

### 1. Exponer el servicio `clientes` localmente

```bash
kubectl -n lab port-forward svc/clientes 8081:8081
```

### 2. Casos de prueba principales

| Escenario | Payload / Condición | Respuesta HTTP esperada |
| :--- | :--- | :---: |
| **Alta válida** | Email nuevo + `direccionId` existente (validado vía Envoy) | `201 Created` |
| **Dirección inexistente** | `direccionId` no encontrado en `direcciones` (`999999`) | `400 Bad Request` |
| **Email duplicado** | Email ya registrado en `clientes.cliente` (`SQLState 23505`) | `409 Conflict` |
| **Upstream caído / timeout** | `direcciones` inaccesible o fuera de presupuesto de tiempo | `503 Service Unavailable` |

```bash
# 201 Created
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Lucia Gomez","email":"lucia.gomez@example.com","telefono":"099222333","direccionId":1}'

# 400 Bad Request (direccionId inexistente)
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Carlos Ruiz","email":"carlos.ruiz@example.com","telefono":"099444555","direccionId":999999}'

# 409 Conflict (email duplicado)
curl -i -s -X POST http://localhost:8081/api/clientes \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Lucia Gomez","email":"lucia.gomez@example.com","telefono":"099222333","direccionId":1}'
```

---

## Observabilidad y Métricas de Sidecars Envoy

Cada pod expone su interfaz de administración Envoy en `localhost` dentro del pod:

* **Sidecar `clientes` (Outbound):** puerto admin `9902` (`outbound_direcciones` -> cluster `direcciones_service`)
* **Sidecar `direcciones` (Inbound):** puerto admin `9901` (`inbound_direcciones` -> cluster `direcciones_app`)

```bash
# Inspeccionar métricas Prometheus del sidecar de clientes
POD_CLI=$(kubectl -n lab get pod -l app=clientes -o jsonpath='{.items[0].metadata.name}')
kubectl -n lab port-forward "$POD_CLI" 19902:9902
curl -s http://localhost:19902/stats/prometheus | grep -E "envoy_cluster_upstream_rq|envoy_cluster_circuit_breakers"
```

---

## Documentación Complementaria

* **[`../../Downloads/ARQUITECTURA_Y_GUIA_ESTUDIO.md`](../../Downloads/ARQUITECTURA_Y_GUIA_ESTUDIO.md)**: Contiene los diagramas de secuencia y modelo de datos, análisis de `ClientesApplication`, `ClienteController` y `ApiExceptionHandler`, diagnóstico de caché en `containerd`, script automatizado en Python (`run_lab_envoy_metrics.py`) y capturas reales de logs y métricas Prometheus.