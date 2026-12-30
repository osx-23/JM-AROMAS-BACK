package pe.jmaromas.api.admin;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import pe.jmaromas.api.admin.service.EstadoWhatsappService;
import pe.jmaromas.api.admin.service.EstadoWhatsappService.ConfiguracionWhatsapp;
import pe.jmaromas.api.admin.service.EstadoWhatsappService.EstadoWhatsappItem;
import pe.jmaromas.api.admin.service.EstadoWhatsappService.ProgramarEstadoRequest;

/** Rutas administrativas para programar y gestionar estados de productos en WhatsApp. */
@RestController
@RequestMapping("/api/v1/admin/estados-whatsapp")
public class EstadosWhatsappAdminController {
    private final EstadoWhatsappService service;

    public EstadosWhatsappAdminController(EstadoWhatsappService service) {
        this.service = service;
    }

    @GetMapping("/configuracion")
    public ConfiguracionWhatsapp configuracion() {
        return service.configuracion();
    }

    @GetMapping
    public List<EstadoWhatsappItem> listar() {
        return service.listar();
    }

    @PostMapping
    public ResponseEntity<EstadoWhatsappItem> programar(
            @RequestAttribute("adminUserId") UUID adminUserId,
            @RequestBody ProgramarEstadoRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.programar(adminUserId, req));
    }

    @PostMapping("/{id}/cancelar")
    public EstadoWhatsappItem cancelar(@PathVariable UUID id) {
        return service.cancelar(id);
    }

    @PostMapping("/{id}/ejecutar")
    public EstadoWhatsappItem ejecutarAhora(@PathVariable UUID id) {
        return service.ejecutarAhora(id);
    }
}
