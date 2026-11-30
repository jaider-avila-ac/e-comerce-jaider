package jaider.ecommerce.pedido;

import jaider.ecommerce.auth.admin.AdminUserRepository;
import jaider.ecommerce.shared.TenantSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/pedidos")
@RequiredArgsConstructor
public class PedidoController {

    private final PedidoService pedidoService;
    private final AdminUserRepository adminUserRepository;
    private final TenantSupport tenantSupport;

    @PersistenceContext
    private EntityManager em;

    @GetMapping
    public List<PedidoResponse> getAll(@RequestParam(required = false) String estado,
            @RequestParam(required = false) Long colaboradorId,
            @RequestParam(required = false) Long sucursalId) {
        return pedidoService.getAll(estado, colaboradorId, sucursalId);
    }

    @GetMapping("/conteos")
    public java.util.Map<String, Long> conteos() {
        return pedidoService.conteosPorEstado();
    }

    @GetMapping("/colaboradores")
    public List<java.util.Map<String, Object>> listarColaboradores() {
        return pedidoService.listarColaboradores();
    }

    @GetMapping("/{idOrNumero}")
    public PedidoResponse getById(@PathVariable String idOrNumero) {
        return pedidoService.getById(idOrNumero);
    }

    @PatchMapping("/{id}/estado")
    @Transactional
    public PedidoResponse updateEstado(@AuthenticationPrincipal UserDetails userDetails,
            @PathVariable Long id, @RequestBody EstadoRequest req) {
        Long adminId = resolverAdminId(userDetails);
        return pedidoService.updateEstado(id, req.estado(), adminId);
    }

    /** null si el principal no corresponde a ningún admin_user activo (no debería pasar, pero
     *  se evita romper el cambio de estado por un problema de resolución de identidad). */
    private Long resolverAdminId(UserDetails userDetails) {
        if (userDetails == null) return null;
        tenantSupport.requireTenant(em);
        return adminUserRepository.findByEmail(userDetails.getUsername())
                .map(a -> a.getId())
                .orElse(null);
    }

    @PostMapping("/{id}/corregir-estado")
    @Transactional
    // SUPERADMIN nunca llega hasta acá: SecurityConfig ya lo excluye de todo /api/v1/** salvo
    // /api/v1/superadmin/** y su propia cuenta (me/logout).
    @PreAuthorize("hasRole('ADMIN')")
    public PedidoResponse corregirEstado(@AuthenticationPrincipal UserDetails userDetails,
            @PathVariable Long id, @RequestBody CorregirEstadoRequest req) {
        Long adminId = resolverAdminId(userDetails);
        return pedidoService.corregirEstado(id, req.estado(), req.motivo(), adminId);
    }

    @PostMapping("/{id}/cancelar")
    @Transactional
    // SUPERADMIN nunca llega hasta acá: SecurityConfig ya lo excluye de todo /api/v1/** salvo
    // /api/v1/superadmin/** y su propia cuenta (me/logout).
    @PreAuthorize("hasRole('ADMIN')")
    public PedidoResponse cancelar(@AuthenticationPrincipal UserDetails userDetails,
            @PathVariable Long id, @RequestBody CancelarPedidoRequest req) {
        Long adminId = resolverAdminId(userDetails);
        return pedidoService.cancelarPorAdmin(id, req.motivo(), req.motivoOtro(), req.nota(), adminId);
    }

    @PostMapping("/{id}/asignarme")
    @Transactional
    public PedidoResponse asignarme(@AuthenticationPrincipal UserDetails userDetails, @PathVariable Long id) {
        Long adminId = resolverAdminId(userDetails);
        return pedidoService.asignarme(id, adminId);
    }

    @PatchMapping("/{id}/asignar")
    @Transactional
    // SUPERADMIN nunca llega hasta acá: SecurityConfig ya lo excluye de todo /api/v1/** salvo
    // /api/v1/superadmin/** y su propia cuenta (me/logout).
    @PreAuthorize("hasRole('ADMIN')")
    public PedidoResponse asignar(@AuthenticationPrincipal UserDetails userDetails,
            @PathVariable Long id, @RequestBody AsignarPedidoRequest req) {
        Long adminId = resolverAdminId(userDetails);
        return pedidoService.asignar(id, req.colaboradorId(), adminId);
    }

    @GetMapping("/{id}/historial-estados")
    public List<java.util.Map<String, Object>> getHistorialEstados(@PathVariable Long id) {
        return pedidoService.getHistorialEstados(id);
    }

    @PostMapping("/{id}/resolver-alerta-stock")
    public PedidoResponse resolverAlertaStock(@PathVariable Long id) {
        return pedidoService.resolverAlertaStock(id);
    }

    @PatchMapping("/{id}/link-seguimiento")
    public PedidoResponse updateSeguimiento(@PathVariable Long id, @RequestBody SeguimientoRequest req) {
        return pedidoService.updateSeguimiento(id, req.transportadora(), req.codigoRastreo(), req.link(), req.mostrar());
    }
}
