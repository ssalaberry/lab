# Laboratorio cloud-native local

Práctica local en Docker Desktop con Kubernetes: PostgreSQL 16, dos microservicios Spring Boot (Java 21) y Envoy como gateway de borde y sidecar.

Namespace: `lab`. Imágenes: `lab/clientes:local` y `lab/direcciones:local` (`imagePullPolicy: Never`).

## Stack

- Java 21, Maven multi-módulo, Spring Boot 3.4.13
- `postgres:16-alpine`, base `lab`, esquemas `clientes` y `direcciones`
- Envoy `envoyproxy/envoy:v1.32.2` (el tag se confirma al desplegarlo)

`clientes` consulta direcciones por `http://127.0.0.1:15001` (outbound del sidecar). Ese Envoy reenvía al Service `direcciones` en el puerto `15006`, y el sidecar de direcciones entrega en `127.0.0.1:8080`. La referencia `direccion_id` es lógica: no hay foreign key entre esquemas.

La contraseña de Postgres del laboratorio es `lab` / `lab`. Sirve solo para esta práctica.

## Puertos

- Java: `8080` (`/api/...` y `/actuator/health`)
- Envoy inbound (sidecar): `15006`
- Envoy outbound (sidecar de clientes): `15001`
- Envoy admin: `9901` (`/stats`, `/clusters`, `/config_dump`, `/ready`), solo por `port-forward`
- Envoy edge: `8080`
- PostgreSQL: `5432`

## Estructura prevista

```text
cloud-native-lab/
  pom.xml
  db/init.sql
  envoy/
    edge.yaml
    sidecar-clientes.yaml
    sidecar-direcciones.yaml
  clientes/
  direcciones/
  k8s/
```

La Fase 0 deja solo el esqueleto Maven. El resto aparece en las fases siguientes.

## Runbook

### Antes de la Fase 1

1. Docker Desktop: Settings, Kubernetes, Enable Kubernetes. Esperar el nodo Ready.
2. `kubectl config use-context docker-desktop`
3. `kubectl get nodes`

### Fase 1 — PostgreSQL

1. `kubectl apply -k k8s`
2. `kubectl -n lab rollout status deploy/postgres`
3. `kubectl -n lab exec deploy/postgres -- psql -U lab -d lab -c '\dt clientes.*' -c '\dt direcciones.*'`

El init corre solo con el datadir vacío. Para regenerar el esquema hay que borrar el PVC.

### Fase 2 — Direcciones y sidecar

1. `docker build -f direcciones/Dockerfile -t lab/direcciones:local .`
2. `kubectl apply -k k8s`
3. `kubectl -n lab rollout status deploy/direcciones`
4. `kubectl -n lab port-forward svc/direcciones 15006:15006`
5. `curl` de alta y lectura contra `localhost:15006/api/direcciones`
6. `kubectl -n lab port-forward deploy/direcciones 9901:9901` y `curl localhost:9901/stats`
7. `kubectl -n lab logs deploy/direcciones -c envoy`

### Fase 3 — Clientes y sidecar outbound

1. `docker build -f clientes/Dockerfile -t lab/clientes:local .`
2. `kubectl apply -k k8s` y esperar `deploy/clientes`
3. `kubectl -n lab port-forward svc/clientes 15006:15006`
4. Crear una dirección, crear un cliente con ese `direccion_id` y comprobar que `GET /api/clientes/{id}` trae la dirección embebida.

### Fase 4 — Gateway de borde

1. `kubectl apply -k k8s` con el Deployment y el Service `envoy-edge`
2. `kubectl -n lab port-forward svc/envoy-edge 8080:8080`
3. Repetir el flujo de la Fase 3 entrando solo por `localhost:8080`

### Fase 5 — Resiliencia

1. Por el edge: crear dirección, crear cliente, leer ambos y borrar.
2. `kubectl -n lab scale deploy/direcciones --replicas=0` y repetir el `GET` del cliente. Revisar retries en el access log y `upstream_rq_retry` en `/stats` del sidecar de clientes.
3. `kubectl -n lab scale deploy/direcciones --replicas=1` y confirmar que el `GET` vuelve a responder.
