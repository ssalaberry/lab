package com.lab.direcciones;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/direcciones")
public class DireccionController {

    private final DireccionRepository repository;

    public DireccionController(DireccionRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<Direccion> findAll() {
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public ResponseEntity<Direccion> findById(@PathVariable Long id) {
        return repository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Direccion create(@Valid @RequestBody Direccion payload) {
        payload.setId(null);
        return repository.save(payload);
    }

    @PutMapping("/{id}")
    public ResponseEntity<Direccion> update(@PathVariable Long id, @Valid @RequestBody Direccion payload) {
        return repository.findById(id)
                .map(existing -> {
                    existing.setCalle(payload.getCalle());
                    existing.setNumero(payload.getNumero());
                    existing.setCiudad(payload.getCiudad());
                    existing.setProvincia(payload.getProvincia());
                    existing.setCodigoPostal(payload.getCodigoPostal());
                    existing.setPais(payload.getPais());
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
}
