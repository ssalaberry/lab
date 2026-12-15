package com.lab.clientes;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/api/clientes")
public class ClienteController {

    private final ClienteRepository repository;
    private final RestClient direccionesRestClient;

    public ClienteController(ClienteRepository repository, RestClient direccionesRestClient) {
        this.repository = repository;
        this.direccionesRestClient = direccionesRestClient;
    }

    @GetMapping
    public List<Cliente> findAll() {
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public ResponseEntity<Cliente> findById(@PathVariable Long id) {
        return repository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Cliente create(@Valid @RequestBody Cliente payload) {
        validarDireccionSiExiste(payload.getDireccionId());
        payload.setId(null);
        payload.setCreatedAt(null);
        return repository.save(payload);
    }

    @PutMapping("/{id}")
    public ResponseEntity<Cliente> update(@PathVariable Long id, @Valid @RequestBody Cliente payload) {
        validarDireccionSiExiste(payload.getDireccionId());
        return repository.findById(id)
                .map(existing -> {
                    existing.setNombre(payload.getNombre());
                    existing.setEmail(payload.getEmail());
                    existing.setTelefono(payload.getTelefono());
                    existing.setDireccionId(payload.getDireccionId());
                    return ResponseEntity.ok(repository.save(existing));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        if (!repository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        repository.deleteById(id);
        return ResponseEntity.noContent().build();
    }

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
}
