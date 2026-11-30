package jaider.ecommerce.cupon;

import java.time.OffsetDateTime;

public record CuponResponse(
        Long id,
        String codigo,
        String tipoDescuento,
        Long valor,
        int maxUsos,
        int usosActuales,
        boolean activo,
        // Fuente única de verdad de si el cupón sirve para algo ahora mismo: "inactivo"
        // (lo apagó el admin), "agotado" (llegó a max_usos aunque siga con activo=true) o
        // "activo". El mismo criterio que ya usan validar()/canjear() en CuponService para
        // decidir si el cupón se puede usar — el panel solo lo muestra, no lo recalcula.
        String estado,
        OffsetDateTime creadoEn
) {
    public static CuponResponse de(Cupon c) {
        String estado = !c.isActivo() ? "inactivo"
                : c.getUsosActuales() >= c.getMaxUsos() ? "agotado"
                : "activo";
        return new CuponResponse(c.getId(), c.getCodigo(), c.getTipoDescuento(), c.getValor(),
                c.getMaxUsos(), c.getUsosActuales(), c.isActivo(), estado, c.getCreadoEn());
    }
}
