package jaider.ecommerce.reporte;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jaider.ecommerce.shared.TenantSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ReporteService {

    private final TenantSupport tenantSupport;

    @PersistenceContext
    private EntityManager em;
    private static final ZoneId BOGOTA = ZoneId.of("America/Bogota");

    // ─── Resumen general ──────────────────────────────────────────────────────

    // Una venta cuenta como ingreso desde "preparando" en adelante — no desde "pagado", porque
    // un pedido recién pagado puede tener una alerta de stock sin resolver (ver alertaStock en
    // Pedido) y todavía no es un ingreso confirmado; y no en "entregado" solamente, porque esa
    // transición ahora también la puede disparar el cliente al confirmar recibido, y esa acción
    // no debe tener ningún efecto en las cuentas. Cancelado/devuelto quedan fuera del conteo.
    @Transactional(readOnly = true)
    public ReporteResumenResponse resumen(String mes, boolean esAdmin, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);

        // Un colaborador SOLO puede ver sus propias cifras — el controller ya le pasa acá su
        // propio id en vez del que haya pedido (ver ReporteController.resolverAdminId). Si por
        // alguna razón no se pudo resolver quién es, nunca se cae a "sin filtrar" (que mostraría
        // la tienda completa) — se responde vacío en vez de arriesgar una fuga de datos.
        if (!esAdmin && colaboradorId == null) {
            return new ReporteResumenResponse(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
        }

        Periodo periodo = periodo(mes);
        String pedidosWhere = (periodo.hasRange() ? " WHERE ped_creado_en >= :start AND ped_creado_en < :end " : " WHERE true ")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";
        String clientesWhere = periodo.hasRange() ? " WHERE usr_creado_en >= :start AND usr_creado_en < :end " : "";

        Object[] row = (Object[]) em.createNativeQuery("""
            SELECT
              COALESCE(SUM(CASE WHEN ped_estado IN ('preparando', 'enviado', 'entregado')
                                 THEN ped_total_centavos END), 0)                                AS total_ingresos,
              COALESCE(SUM(CASE WHEN ped_estado IN ('preparando', 'enviado', 'entregado')
                                 THEN ped_envio_centavos END), 0)                                AS ingresos_envio,
              COALESCE(SUM(CASE WHEN ped_estado IN ('preparando', 'enviado', 'entregado')
                                 THEN ped_descuento_centavos END), 0)                             AS total_descuentos,
              -- PENDIENTE_DUO_CHIC: de ese total, cuánto es específicamente por cupón (online) —
              -- ped_cupon_id solo lo pone el checkout online, nunca venta local (ver
              -- VentaLocalService, que nunca toca esa columna) — así el admin distingue un
              -- descuento manual de mostrador de uno por cupón, en vez de verlos mezclados.
              COALESCE(SUM(CASE WHEN ped_estado IN ('preparando', 'enviado', 'entregado') AND ped_cupon_id IS NOT NULL
                                 THEN ped_descuento_centavos END), 0)                             AS total_descuentos_cupon,
              COALESCE(SUM(CASE WHEN ped_estado = 'pagado' THEN ped_total_centavos END), 0)      AS ingresos_pendientes,
              COUNT(*)                                                                          AS total_pedidos,
              COUNT(*) FILTER (WHERE ped_estado IN ('pagado', 'preparando', 'enviado')) AS en_proceso
            FROM pedidos
            """ + pedidosWhere)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getSingleResult();

        long totalIngresosCentavos = ((Number) row[0]).longValue();
        // "Envío" cobrado dentro de esos ingresos (siempre 0 si el pedido fue "contra entrega" —
        // ver Tienda.envioModo/Pedido.envioContraEntrega); el resto es venta real de producto.
        long ingresosEnvioCentavos = ((Number) row[1]).longValue();
        long ingresosProductosCentavos = totalIngresosCentavos - ingresosEnvioCentavos;
        long totalDescuentosCentavos = ((Number) row[2]).longValue();
        long totalDescuentosCuponCentavos = ((Number) row[3]).longValue();
        long ingresosPendientesCentavos = ((Number) row[4]).longValue();
        long totalPedidos          = ((Number) row[5]).longValue();
        long pedidosEnProceso      = ((Number) row[6]).longValue();

        Number rowClientes = (Number) em.createNativeQuery("""
            SELECT
              COUNT(*) AS total
            FROM usuarios
            """ + clientesWhere)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .getSingleResult();

        long totalClientes  = rowClientes.longValue();

        Object[] rowProd = (Object[]) em.createNativeQuery("""
            SELECT COUNT(*), COUNT(*) FILTER (WHERE prd_activo = true)
            FROM productos
            """).getSingleResult();

        long totalProductos   = ((Number) rowProd[0]).longValue();
        long productosActivos = ((Number) rowProd[1]).longValue();

        long ticketPromedio = totalPedidos > 0 ? (totalIngresosCentavos / 100L) / totalPedidos : 0L;

        // Ya no se redacta el dinero: si llegamos hasta acá, o es admin (ve lo que haya pedido
        // filtrar, incluida la tienda completa) o es un colaborador viendo EXCLUSIVAMENTE lo
        // suyo (colaboradorId ya viene forzado a su propio id) — en ningún caso es dinero ajeno.
        return new ReporteResumenResponse(
                totalIngresosCentavos / 100L,
                totalIngresosCentavos / 100L,
                ingresosProductosCentavos / 100L,
                ingresosEnvioCentavos / 100L,
                totalDescuentosCentavos / 100L,
                totalDescuentosCuponCentavos / 100L,
                ingresosPendientesCentavos / 100L,
                totalPedidos,
                totalPedidos,
                pedidosEnProceso,
                ticketPromedio,
                totalClientes,
                totalClientes,
                totalProductos,
                productosActivos
        );
    }

    // ─── Pedidos por estado ───────────────────────────────────────────────────

    // El Dashboard (todo el staff) y Reportes (solo admin) comparten este endpoint — igual que en
    // resumen(), un colaborador solo ve el desglose de SUS propios pedidos (colaboradorId ya
    // viene forzado a su propio id desde el controller cuando no es admin).
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> pedidosPorEstado(String mes, boolean esAdmin, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);
        if (!esAdmin && colaboradorId == null) return List.of();
        Periodo periodo = periodo(mes);
        String where = (periodo.hasRange() ? "WHERE ped_creado_en >= :start AND ped_creado_en < :end " : "WHERE true ")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";

        List<Object[]> rows = em.createNativeQuery("""
            SELECT ped_estado::text, COUNT(*), COALESCE(SUM(ped_total_centavos), 0)
            FROM pedidos
            """ + where + """
            GROUP BY ped_estado
            ORDER BY COUNT(*) DESC
            """)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getResultList();

        List<Map<String, Object>> result = new ArrayList<>();
        long maxCantidad = rows.stream().mapToLong(r -> ((Number) r[1]).longValue()).max().orElse(1L);
        for (Object[] r : rows) {
            Map<String, Object> item = new java.util.HashMap<>();
            item.put("estado", r[0]);
            item.put("cantidad", ((Number) r[1]).longValue());
            item.put("total", ((Number) r[2]).longValue() / 100L);
            item.put("porcentaje_grafica", ((Number) r[1]).longValue() * 100L / maxCantidad);
            result.add(item);
        }
        return result;
    }

    // ─── Productos más vendidos ───────────────────────────────────────────────

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> productosMasVendidos(String mes, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);
        Periodo periodo = periodo(mes);
        String where = (periodo.hasRange() ? "AND p.ped_creado_en >= :start AND p.ped_creado_en < :end " : "")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR p.ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR p.ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";

        List<Object[]> rows = em.createNativeQuery("""
            SELECT
              pi.pi_prd_id,
              pi.pi_nombre_snap,
              SUM(pi.pi_cantidad)                       AS unidades,
              -- El descuento (venta local o cupón) es sobre todo el pedido, no por ítem — se
              -- reparte proporcionalmente al peso de cada ítem en el subtotal de SU pedido, para
              -- que la suma de "más vendidos" cuadre con lo realmente cobrado (ped_total_centavos
              -- en el resumen), no con el precio de lista antes del descuento.
              SUM(pi.pi_subtotal_centavos
                  * (p.ped_subtotal_centavos - p.ped_descuento_centavos)
                  / NULLIF(p.ped_subtotal_centavos, 0)::numeric)             AS total_centavos,
              (SELECT pim.pi_url FROM producto_imagenes pim
               WHERE pim.pi_prd_id = pi.pi_prd_id AND pim.pi_tipo = 'imagen'
               ORDER BY pim.pi_orden ASC LIMIT 1)      AS imagen_url
            FROM pedido_items pi
            JOIN pedidos p ON p.ped_id = pi.pi_ped_id
            WHERE p.ped_estado IN ('preparando', 'enviado', 'entregado')
            """ + where + """
            GROUP BY pi.pi_prd_id, pi.pi_nombre_snap
            ORDER BY unidades DESC
            LIMIT 10
            """)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getResultList();

        List<Map<String, Object>> result = new ArrayList<>();
        for (Object[] r : rows) {
            result.add(Map.of(
                    "prd_id",    ((Number) r[0]).longValue(),
                    "nombre",    r[1],
                    "unidades",  ((Number) r[2]).longValue(),
                    "total",     ((Number) r[3]).longValue() / 100L,
                    "imagen_url", r[4] != null ? r[4] : ""
            ));
        }
        return result;
    }

    // ─── Detalle de ventas (línea por línea) ──────────────────────────────────

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> ventasDetalle(String mes, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);
        Periodo periodo = periodo(mes);
        String where = (periodo.hasRange() ? "AND p.ped_creado_en >= :start AND p.ped_creado_en < :end " : "")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR p.ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR p.ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";

        // Igual que productosMasVendidos: el descuento es del pedido completo, no por ítem (no
        // se guarda por separado en pi_descuento_unitario_centavos), así que se reparte
        // proporcional al peso de este ítem en el subtotal de SU pedido.
        List<Object[]> rows = em.createNativeQuery("""
            SELECT
              p.ped_numero,
              p.ped_creado_en,
              pi.pi_nombre_snap,
              pi.pi_variantes_snap ->> 'talla'  AS talla,
              pi.pi_variantes_snap ->> 'color'  AS color,
              pi.pi_cantidad,
              pi.pi_precio_unitario_centavos,
              pi.pi_subtotal_centavos,
              ROUND(pi.pi_subtotal_centavos
                  * p.ped_descuento_centavos
                  / NULLIF(p.ped_subtotal_centavos, 0)::numeric)            AS descuento_centavos,
              p.ped_cupon_codigo
            FROM pedido_items pi
            JOIN pedidos p ON p.ped_id = pi.pi_ped_id
            WHERE p.ped_estado IN ('preparando', 'enviado', 'entregado')
            """ + where + """
            ORDER BY p.ped_creado_en DESC
            LIMIT 200
            """)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getResultList();

        List<Map<String, Object>> result = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("numero",    r[0]);
            item.put("fecha",     r[1]);
            item.put("nombre",    r[2]);
            item.put("talla",     r[3]);
            item.put("color",     r[4]);
            item.put("cantidad",  ((Number) r[5]).intValue());
            item.put("precio",    ((Number) r[6]).longValue() / 100L);
            item.put("subtotal",  ((Number) r[7]).longValue() / 100L);
            item.put("descuento", r[8] != null ? ((Number) r[8]).longValue() / 100L : 0L);
            item.put("cupon_codigo", r[9]);
            result.add(item);
        }
        return result;
    }

    // ─── Ventas por categoría ─────────────────────────────────────────────────

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> ventasPorCategoria(String mes, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);
        Periodo periodo = periodo(mes);
        String where = (periodo.hasRange() ? "AND p.ped_creado_en >= :start AND p.ped_creado_en < :end " : "")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR p.ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR p.ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";

        List<Object[]> rows = em.createNativeQuery("""
            SELECT
              c.cat_nombre,
              -- Mismo reparto proporcional del descuento del pedido que productosMasVendidos() —
              -- ver ese comentario.
              SUM(pi.pi_subtotal_centavos
                  * (p.ped_subtotal_centavos - p.ped_descuento_centavos)
                  / NULLIF(p.ped_subtotal_centavos, 0)::numeric)             AS total_centavos,
              SUM(pi.pi_cantidad)          AS unidades
            FROM pedido_items pi
            JOIN pedidos p   ON p.ped_id   = pi.pi_ped_id
            JOIN productos pr ON pr.prd_id  = pi.pi_prd_id
            JOIN categorias c ON c.cat_id   = pr.prd_cat_id
            WHERE p.ped_estado IN ('preparando', 'enviado', 'entregado')
            """ + where + """
            GROUP BY c.cat_nombre
            ORDER BY total_centavos DESC
            """)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getResultList();

        List<Map<String, Object>> result = new ArrayList<>();
        long maxTotal = rows.stream().mapToLong(r -> ((Number) r[1]).longValue()).max().orElse(1L);
        for (Object[] r : rows) {
            result.add(Map.of(
                    "categoria", r[0],
                    "total",     ((Number) r[1]).longValue() / 100L,
                    "unidades",  ((Number) r[2]).longValue(),
                    "porcentaje_grafica", ((Number) r[1]).longValue() * 100L / maxTotal
            ));
        }
        return result;
    }

    // ─── Ventas por canal (online vs. mostrador) ─────────────────────────────

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> ventasPorCanal(String mes, Long colaboradorId, Long sucursalId) {
        tenantSupport.requireTenant(em);
        Periodo periodo = periodo(mes);
        String where = (periodo.hasRange() ? "AND p.ped_creado_en >= :start AND p.ped_creado_en < :end " : "")
                + " AND (CAST(:colaboradorId AS BIGINT) IS NULL OR p.ped_colaborador_id = CAST(:colaboradorId AS BIGINT)) "
                + " AND (CAST(:sucursalId AS BIGINT) IS NULL OR p.ped_sucursal_id = CAST(:sucursalId AS BIGINT)) ";

        // La subconsulta correlacionada de unidades (en vez de un JOIN directo a pedido_items)
        // evita el "fan-out": un JOIN normal multiplicaría ped_total_centavos por cada ítem del
        // pedido antes de sumarlo, inflando el total.
        List<Object[]> rows = em.createNativeQuery("""
            SELECT
              p.ped_canal::text,
              COUNT(*)                                AS pedidos,
              COALESCE(SUM(p.ped_total_centavos), 0)  AS total_centavos,
              COALESCE(SUM((SELECT SUM(pi.pi_cantidad) FROM pedido_items pi
                             WHERE pi.pi_ped_id = p.ped_id)), 0) AS unidades
            FROM pedidos p
            WHERE p.ped_estado IN ('preparando', 'enviado', 'entregado')
            """ + where + """
            GROUP BY p.ped_canal
            ORDER BY total_centavos DESC
            """)
            .unwrap(org.hibernate.query.NativeQuery.class)
            .setProperties(periodo.params())
            .setParameter("colaboradorId", colaboradorId)
            .setParameter("sucursalId", sucursalId)
            .getResultList();

        List<Map<String, Object>> result = new ArrayList<>();
        for (Object[] r : rows) {
            result.add(Map.of(
                    "canal",    r[0],
                    "pedidos",  ((Number) r[1]).longValue(),
                    "total",    ((Number) r[2]).longValue() / 100L,
                    "unidades", ((Number) r[3]).longValue()
            ));
        }
        return result;
    }

    private Periodo periodo(String mes) {
        if (mes == null || mes.isBlank()) return new Periodo(null, null);
        YearMonth ym = YearMonth.parse(mes);
        OffsetDateTime start = ym.atDay(1).atStartOfDay(BOGOTA).toOffsetDateTime();
        OffsetDateTime end = ym.plusMonths(1).atDay(1).atStartOfDay(BOGOTA).toOffsetDateTime();
        return new Periodo(start, end);
    }

    private record Periodo(OffsetDateTime start, OffsetDateTime end) {
        boolean hasRange() {
            return start != null && end != null;
        }

        Map<String, Object> params() {
            return hasRange() ? Map.of("start", start, "end", end) : Map.of();
        }
    }
}
