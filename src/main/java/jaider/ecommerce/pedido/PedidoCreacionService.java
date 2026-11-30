package jaider.ecommerce.pedido;

import com.fasterxml.jackson.databind.ObjectMapper;
import jaider.ecommerce.cupon.Cupon;
import jaider.ecommerce.cupon.CuponService;
import jaider.ecommerce.geo.ColombiaGeoService;
import jaider.ecommerce.shared.TenantSupport;
import jaider.ecommerce.tienda.envio.CotizacionParaCongelar;
import jaider.ecommerce.tienda.envio.CotizacionTokenService;
import jaider.ecommerce.tienda.envio.EnvioCotizacionResponse;
import jaider.ecommerce.tienda.envio.ItemParaPaquete;
import jaider.ecommerce.tienda.envio.PaqueteCalculado;
import jaider.ecommerce.tienda.envio.PaqueteCalculoService;
import jaider.ecommerce.usuario.cliente.ClienteDireccionRequest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.NoResultException;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Crea el pedido y sus ítems como snapshot congelado del carrito en el momento del checkout.
 * Bean separado de PedidoCheckoutService para que sus métodos @Transactional se invoquen
 * siempre a través del proxy de Spring (evita el problema de auto-invocación).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PedidoCreacionService {

    private final TenantSupport tenantSupport;
    private final ObjectMapper objectMapper;
    private final PedidoService pedidoService;
    private final ColombiaGeoService geoService;
    private final CotizacionTokenService cotizacionTokenService;
    private final PaqueteCalculoService paqueteCalculoService;
    private final CuponService cuponService;

    @PersistenceContext
    private EntityManager em;

    private static final SecureRandom RANDOM = new SecureRandom();

    public record ItemCarrito(Long prdId, Long varId, int cantidad, long precioCentavos,
                               String nombre, String imagen, String talla, String color) {
    }

    public record PedidoCreado(Long pedId, String numero, long totalCentavos) {
    }

    /** Snapshot del pago más reciente de un pedido — usado por IdempotenciaGuard para reconciliar
     *  una operación reclamada (ver TERCERA_AUDITORIA_FUNCIONAL_E_IDEMPOTENCIA.md I-05) sin volver
     *  a ejecutar ningún efecto: primero se mira qué quedó persistido antes de decidir si hace
     *  falta consultar al gateway. */
    public record PagoInfo(Long pagoId, String estado, String referencia, String gatewayTxId,
                            String motivoRechazo, long montoCentavos, String numeroPedido) {
    }

    @Transactional
    public PedidoCreado crearDesdeCarrito(Long usrId, Long tndId, Long direccionId,
                                           ClienteDireccionRequest direccionInline, String notas,
                                           String cotizacionToken, String cuponCodigo) {
        tenantSupport.requireTenant(em);

        List<ItemCarrito> items = cargarCarritoValidado(usrId);

        Object[] envioConfig = (Object[]) em.createNativeQuery("""
                SELECT tnd_envio_modo, tnd_envio_gratis_activo, tnd_envio_gratis_desde_centavos, tnd_envio_costo_centavos
                FROM tiendas WHERE tnd_id = :tndId
                """).setParameter("tndId", tndId).getSingleResult();
        String envioModo = (String) envioConfig[0];
        Map<String, Object> dirSnapshot = resolverDireccion(usrId, tndId, direccionId, direccionInline, envioModo);

        long subtotal = items.stream().mapToLong(i -> i.precioCentavos() * i.cantidad()).sum();
        // "contra entrega" (default — ver Tienda.envioModo): el envío no se cobra en el checkout
        // online, el cliente le paga al transportador al recibir. Se guarda el modo vigente al
        // momento de la compra en el propio pedido (ped_envio_contra_entrega) para que quede fijo
        // en el historial aunque el admin cambie la configuración después.
        // El envío gratis por monto mínimo también aplica en "contra entrega": si se alcanza, la
        // tienda asume el flete y el pedido queda SIN contra entrega (el cliente no paga nada al
        // recibir). Misma regla que CarritoService.obtener — lo mostrado en el carrito es lo cobrado.
        boolean envioGratis = Boolean.TRUE.equals(envioConfig[1])
                && subtotal >= ((Number) envioConfig[2]).longValue();
        boolean envioContraEntrega = "contra_entrega".equals(envioModo) && !envioGratis;
        long envio;
        Map<String, Object> cotizacionSnapshot = null;
        if (envioContraEntrega || envioGratis) {
            envio = 0L;
        } else if ("envia".equals(envioModo)) {
            // Corrección de auditoría (2026-09-01): una dirección INLINE (no guardada) se colaba
            // por la rama del costo fijo, cobrando algo distinto de lo real — una tienda con
            // envío calculado exige una dirección guardada, sin excepción, para poder cotizar de
            // verdad (esto ya es lo único que de hecho usa el frontend real, ver CartPage.jsx).
            if (direccionId == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Esta tienda calcula el envío real — guarda una dirección antes de pagar");
            }
            // Corrección de auditoría (2026-09-01, tercera vuelta): antes se volvía a cotizar
            // desde cero acá — si la tarifa cambiaba o respondía otra transportadora entre la
            // cotización que vio el cliente en el carrito y este momento, se cobraba algo
            // DISTINTO de lo que se mostró. Ahora se EXIGE el token firmado que devolvió esa
            // cotización (CotizacionTokenService) — nunca se vuelve a llamar a Envia acá, así que
            // lo cobrado es matemáticamente lo mismo que lo mostrado. Los paquetes (dimensiones)
            // sí se recalculan del carrito actual — son puramente derivados del carrito, no de
            // ninguna respuesta de Envia, así que no hay riesgo de inconsistencia ahí.
            List<PaqueteCalculado> paquetes = paqueteCalculoService.calcular(
                    items.stream().map(i -> new ItemParaPaquete(i.prdId(), i.cantidad())).toList());
            String claveDestino = cotizacionTokenService.claveDestino(
                    valor(dirSnapshot, "contacto_nombre"), valor(dirSnapshot, "contacto_telefono"),
                    valor(dirSnapshot, "direccion"), valor(dirSnapshot, "municipio"),
                    valor(dirSnapshot, "departamento"), valor(dirSnapshot, "codigo_postal"));
            String huellaCarrito = cotizacionTokenService.huellaCotizacion(paquetes, subtotal, claveDestino);
            var firmada = cotizacionTokenService.verificar(cotizacionToken, usrId, tndId, direccionId, huellaCarrito)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "La cotización de envío expiró o el carrito cambió — vuelve al carrito para confirmar el precio actualizado"));
            envio = firmada.precioCentavos();
            EnvioCotizacionResponse respuestaCongelada = new EnvioCotizacionResponse(firmada.precioCentavos(),
                    firmada.carrier(), firmada.servicioDescripcion(), firmada.servicioCodigo(),
                    firmada.tiempoEstimado(), firmada.estimado(), null);
            cotizacionSnapshot = construirSnapshotCotizacion(new CotizacionParaCongelar(respuestaCongelada, paquetes));
        } else {
            envio = ((Number) envioConfig[3]).longValue();
        }

        // PENDIENTE_DUO_CHIC: el cupón se canjea (consume un uso) acá mismo, en la misma
        // transacción que crea el pedido — no al confirmar el pago. Un pedido abandonado sin
        // pagar sí "gasta" el uso; es la misma idea de "reservar" el cupón al iniciar la compra,
        // y evita el problema mucho peor de cobrar por Wompi un total ya descontado sin poder
        // garantizar después que el cupón seguía disponible. Al estar dentro de
        // IdempotenciaGuard.ejecutar() (ver PedidoCheckoutService), un reintento con la misma
        // Idempotency-Key nunca vuelve a canjear el mismo cupón dos veces.
        long descuentoCupon = 0L;
        Long cuponId = null;
        String cuponCodigoNormalizado = null;
        if (cuponCodigo != null && !cuponCodigo.isBlank()) {
            Cupon cupon = cuponService.canjear(tndId, cuponCodigo);
            descuentoCupon = cuponService.calcularDescuento(cupon, subtotal);
            cuponId = cupon.getId();
            cuponCodigoNormalizado = cupon.getCodigo();
        }
        long total = subtotal + envio - descuentoCupon;
        // PENDIENTE_DUO_CHIC: nunca se permite un pedido en $0 — calcularDescuento() ya topa el
        // descuento al subtotal (nunca lo supera), pero un cupón de 100% combinado con envío
        // gratis/contra entrega sí puede dejar el TOTAL en 0. Si esto pasa, se rechaza el checkout
        // completo ANTES de insertar nada: al estar antes del INSERT, la excepción revierte toda
        // la transacción, incluido el canje del cupón de arriba (nunca queda "gastado" por un
        // intento que de todos modos se iba a rechazar).
        if (total <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, cuponId != null
                    ? "Ese cupón dejaría tu pedido en $0 — no se pueden hacer compras por ese valor."
                    : "El total del pedido no puede ser $0.");
        }
        String numero = generarNumeroUnico();

        Number pedIdNum = (Number) em.createNativeQuery("""
                INSERT INTO pedidos (ped_tnd_id, ped_usr_id, ped_numero, ped_dir_snapshot,
                                      ped_subtotal_centavos, ped_envio_centavos, ped_descuento_centavos,
                                      ped_total_centavos, ped_notas, ped_envio_contra_entrega,
                                      ped_envio_cotizacion_snapshot, ped_cupon_id, ped_cupon_codigo)
                VALUES (:tndId, :usrId, :numero, CAST(:dirSnapshot AS jsonb), :subtotal, :envio, :descuentoCupon,
                        :total, :notas, :envioContraEntrega, CAST(:cotizacionSnapshot AS jsonb),
                        :cuponId, :cuponCodigo)
                RETURNING ped_id
                """)
                .setParameter("tndId", tndId)
                .setParameter("usrId", usrId)
                .setParameter("numero", numero)
                .setParameter("dirSnapshot", toJson(dirSnapshot))
                .setParameter("subtotal", subtotal)
                .setParameter("envio", envio)
                .setParameter("descuentoCupon", descuentoCupon)
                .setParameter("total", total)
                .setParameter("notas", (notas != null && !notas.isBlank()) ? notas.trim() : null)
                .setParameter("envioContraEntrega", envioContraEntrega)
                .setParameter("cotizacionSnapshot", cotizacionSnapshot != null ? toJson(cotizacionSnapshot) : null)
                .setParameter("cuponId", cuponId)
                .setParameter("cuponCodigo", cuponCodigoNormalizado)
                .getSingleResult();
        Long pedId = pedIdNum.longValue();

        for (ItemCarrito item : items) {
            Map<String, Object> variantesSnap = new LinkedHashMap<>();
            if (item.talla() != null) variantesSnap.put("talla", item.talla());
            if (item.color() != null) variantesSnap.put("color", item.color());

            em.createNativeQuery("""
                    INSERT INTO pedido_items (pi_ped_id, pi_prd_id, pi_var_id, pi_nombre_snap, pi_imagen_snap,
                                               pi_variantes_snap, pi_precio_unitario_centavos, pi_cantidad, pi_subtotal_centavos)
                    VALUES (:pedId, :prdId, :varId, :nombre, :imagen, CAST(:variantesSnap AS jsonb), :precio, :cantidad, :subtotal)
                    """)
                    .setParameter("pedId", pedId)
                    .setParameter("prdId", item.prdId())
                    .setParameter("varId", item.varId())
                    .setParameter("nombre", item.nombre())
                    .setParameter("imagen", item.imagen())
                    .setParameter("variantesSnap", toJson(variantesSnap))
                    .setParameter("precio", item.precioCentavos())
                    .setParameter("cantidad", item.cantidad())
                    .setParameter("subtotal", item.precioCentavos() * item.cantidad())
                    .executeUpdate();
        }

        em.createNativeQuery("""
                INSERT INTO pedido_historial_estados (phe_ped_id, phe_estado)
                VALUES (:pedId, CAST('pendiente_pago' AS estado_pedido))
                """)
                .setParameter("pedId", pedId)
                .executeUpdate();

        log.info("[Checkout] Pedido {} ({}) creado para usuario {} — total {} centavos", pedId, numero, usrId, total);
        return new PedidoCreado(pedId, numero, total);
    }

    /** Subtotal del carrito actual del usuario — misma fuente de verdad que crearDesdeCarrito(),
     *  para que la previsualización del cupón en el carrito (CuponPublicController) calcule el
     *  descuento sobre el mismo monto que de verdad se cobrará, nunca sobre lo que mande el
     *  cliente (ver Q-04: no confiar en montos que vengan del frontend). */
    @Transactional(readOnly = true)
    public long subtotalCarritoActual(Long usrId) {
        tenantSupport.requireTenant(em);
        return cargarCarritoValidado(usrId).stream().mapToLong(i -> i.precioCentavos() * i.cantidad()).sum();
    }

    private String valor(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value != null ? String.valueOf(value) : null;
    }

    @Transactional
    public Long crearPago(Long pedId, Long usrId, String referencia, long montoCentavos, String metodo) {
        tenantSupport.requireTenant(em);
        Number pagIdNum = (Number) em.createNativeQuery("""
                INSERT INTO pagos (pag_ped_id, pag_usr_id, pag_referencia, pag_proveedor, pag_metodo, pag_monto_centavos)
                VALUES (:pedId, :usrId, :referencia, CAST('WOMPI' AS proveedor_pago), CAST(:metodo AS metodo_pago), :monto)
                RETURNING pag_id
                """)
                .setParameter("pedId", pedId)
                .setParameter("usrId", usrId)
                .setParameter("referencia", referencia)
                .setParameter("metodo", metodo)
                .setParameter("monto", montoCentavos)
                .getSingleResult();
        return pagIdNum.longValue();
    }

    /** Snapshot estable del carrito actual del usuario (producto/variante/cantidad/precio),
     *  ordenado de forma determinística — para incluir en la firma de idempotencia del checkout
     *  (ver TERCERA/CUARTA_AUDITORIA..., Q-04): el DTO del request (dirección, notas) no dice QUÉ
     *  se está comprando, así que dos carritos distintos con la misma dirección podían tratarse
     *  como la misma intención. Con esto, si el carrito cambia entre un intento y otro, la firma
     *  cambia y el backend ya no confunde ambos intentos. */
    @Transactional(readOnly = true)
    public List<String> firmarCarrito(Long usrId) {
        tenantSupport.requireTenant(em);
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("""
                SELECT ci.ci_prd_id, ci.ci_var_id, ci.ci_cantidad, ci.ci_precio_snap_centavos
                FROM carrito_items ci
                JOIN carritos c ON c.car_id = ci.ci_car_id
                WHERE c.car_usr_id = :usrId
                """)
                .setParameter("usrId", usrId)
                .getResultList();

        return rows.stream()
                .map(r -> "%s:%s:%s:%s".formatted(r[0], r[1] == null ? "-" : r[1], r[2], r[3]))
                .sorted()
                .toList();
    }

    @Transactional(readOnly = true)
    public Optional<PagoInfo> obtenerUltimoPago(Long pedId) {
        tenantSupport.requireTenant(em);
        try {
            Object[] row = (Object[]) em.createNativeQuery("""
                    SELECT p.pag_id, p.pag_estado::text, p.pag_referencia, p.pag_gateway_tx_id,
                           p.pag_motivo_rechazo, p.pag_monto_centavos, ped.ped_numero
                    FROM pagos p JOIN pedidos ped ON ped.ped_id = p.pag_ped_id
                    WHERE p.pag_ped_id = :pedId
                    ORDER BY p.pag_id DESC LIMIT 1
                    """)
                    .setParameter("pedId", pedId)
                    .getSingleResult();
            return Optional.of(new PagoInfo(
                    ((Number) row[0]).longValue(), (String) row[1], (String) row[2], (String) row[3],
                    (String) row[4], ((Number) row[5]).longValue(), (String) row[6]
            ));
        } catch (NoResultException e) {
            return Optional.empty();
        }
    }

    @Transactional(readOnly = true)
    public String obtenerEmail(Long usrId) {
        tenantSupport.requireTenant(em);
        return (String) em.createNativeQuery("SELECT usr_email FROM usuarios WHERE usr_id = :id")
                .setParameter("id", usrId)
                .getSingleResult();
    }

    private static final java.util.Set<String> ESTADOS_CONFIRMABLES = java.util.Set.of("enviado", "entregado");

    /**
     * El cliente confirma que ya recibió su pedido. Independiente de que el admin lo haya
     * marcado o no como "entregado" (no hay integración con transportadoras, así que
     * normalmente es el cliente quien primero confirma la entrega real). Si el pedido
     * todavía está en "enviado", esta confirmación también lo hace pasar a "entregado".
     */
    @Transactional
    public void confirmarRecibido(Long usrId, Long tndId, String numero) {
        tenantSupport.requireTenant(em);

        Object[] row;
        try {
            row = (Object[]) em.createNativeQuery("""
                    SELECT ped_id, ped_estado::text
                    FROM pedidos WHERE ped_numero = :numero AND ped_usr_id = :usrId AND ped_tnd_id = :tndId
                    """)
                    .setParameter("numero", numero)
                    .setParameter("usrId", usrId)
                    .setParameter("tndId", tndId)
                    .getSingleResult();
        } catch (NoResultException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pedido no encontrado");
        }

        Long pedId = ((Number) row[0]).longValue();
        String estado = (String) row[1];
        if (!ESTADOS_CONFIRMABLES.contains(estado)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Todavía no se puede confirmar la entrega de este pedido");
        }

        em.createNativeQuery("""
                UPDATE pedidos SET ped_confirmado_cliente_en = now()
                WHERE ped_id = :id AND ped_confirmado_cliente_en IS NULL
                """)
                .setParameter("id", pedId)
                .executeUpdate();

        if ("enviado".equals(estado)) {
            pedidoService.updateEstado(pedId, "entregado", null);
        }
    }

    /** Estado del pedido y su último pago, para que el frontend haga polling tras el checkout. */
    @Transactional(readOnly = true)
    public Map<String, Object> consultarEstado(Long usrId, Long tndId, String numero) {
        tenantSupport.requireTenant(em);

        Object[] row;
        try {
            row = (Object[]) em.createNativeQuery("""
                    SELECT ped_id, ped_numero, ped_estado::text, ped_total_centavos, ped_creado_en,
                           ped_link_seguimiento, ped_confirmado_cliente_en,
                           ped_transportadora, ped_codigo_rastreo, ped_mostrar_seguimiento
                    FROM pedidos WHERE ped_numero = :numero AND ped_usr_id = :usrId AND ped_tnd_id = :tndId
                    """)
                    .setParameter("numero", numero)
                    .setParameter("usrId", usrId)
                    .setParameter("tndId", tndId)
                    .getSingleResult();
        } catch (NoResultException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pedido no encontrado");
        }

        Long pedId = ((Number) row[0]).longValue();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", pedId);
        result.put("numero", row[1]);
        result.put("estado", row[2]);
        result.put("total", ((Number) row[3]).longValue() / 100L);
        result.put("creado_en", row[4]);
        result.put("link_seguimiento", row[5]);
        result.put("confirmado_cliente_en", row[6]);
        result.put("transportadora", row[7]);
        result.put("codigo_rastreo", row[8]);
        result.put("mostrar_seguimiento", row[9]);

        @SuppressWarnings("unchecked")
        List<Object[]> pagos = em.createNativeQuery("""
                SELECT pag_estado::text, pag_metodo::text, pag_motivo_rechazo
                FROM pagos WHERE pag_ped_id = :pedId ORDER BY pag_id DESC LIMIT 1
                """)
                .setParameter("pedId", pedId)
                .getResultList();
        if (!pagos.isEmpty()) {
            Object[] p = pagos.get(0);
            result.put("pago_estado", p[0]);
            result.put("pago_metodo", p[1]);
            result.put("pago_motivo_rechazo", p[2]);
        }
        return result;
    }

    // ── Carrito → ítems validados ───────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listarComprasAprobadas(Long usrId, Long tndId) {
        tenantSupport.requireTenant(em);

        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("""
                SELECT DISTINCT p.ped_id, p.ped_numero, p.ped_estado::text, p.ped_subtotal_centavos,
                       p.ped_descuento_centavos, p.ped_envio_centavos, p.ped_total_centavos,
                       p.ped_dir_snapshot::text, p.ped_notas, p.ped_alerta_stock, p.ped_link_seguimiento,
                       p.ped_creado_en, p.ped_confirmado_cliente_en,
                       p.ped_transportadora, p.ped_codigo_rastreo, p.ped_mostrar_seguimiento,
                       p.ped_cancel_motivo, p.ped_cancel_motivo_otro, p.ped_cancel_nota, p.ped_cancelado_en,
                       p.ped_envio_contra_entrega, p.ped_cupon_codigo
                FROM pedidos p
                JOIN pagos pg ON pg.pag_ped_id = p.ped_id AND pg.pag_estado = CAST('APPROVED' AS estado_pago)
                WHERE p.ped_usr_id = :usrId AND p.ped_tnd_id = :tndId
                ORDER BY p.ped_creado_en DESC
                """)
                .setParameter("usrId", usrId)
                .setParameter("tndId", tndId)
                .getResultList();

        if (rows.isEmpty()) return List.of();

        List<Long> pedIds = rows.stream().map(r -> ((Number) r[0]).longValue()).toList();
        Map<Long, List<Map<String, Object>>> itemsPorPedido = cargarItemsPorPedido(pedIds);
        Map<Long, String> metodoPorPedido = cargarMetodoPagoPorPedido(pedIds);
        Map<Long, Map<String, Object>> reembolsoPorPedido = cargarReembolsoPorPedido(pedIds);

        List<Map<String, Object>> compras = new ArrayList<>();
        for (Object[] row : rows) {
            Long pedId = ((Number) row[0]).longValue();
            Map<String, Object> compra = new LinkedHashMap<>();
            compra.put("id", pedId);
            compra.put("numero", row[1]);
            compra.put("estado", row[2]);
            compra.put("subtotal", ((Number) row[3]).longValue() / 100L);
            compra.put("descuento", ((Number) row[4]).longValue() / 100L);
            compra.put("envio", ((Number) row[5]).longValue() / 100L);
            compra.put("total", ((Number) row[6]).longValue() / 100L);
            compra.put("dir_snapshot", fromJson((String) row[7]));
            compra.put("notas", row[8]);
            compra.put("alerta_stock", row[9]);
            compra.put("link_seguimiento", row[10]);
            compra.put("creado_en", row[11]);
            compra.put("confirmado_cliente_en", row[12]);
            compra.put("transportadora", row[13]);
            compra.put("codigo_rastreo", row[14]);
            compra.put("mostrar_seguimiento", row[15]);
            compra.put("cancel_motivo", row[16]);
            compra.put("cancel_motivo_otro", row[17]);
            compra.put("cancel_nota", row[18]);
            compra.put("cancelado_en", row[19]);
            compra.put("envio_contra_entrega", row[20]);
            compra.put("cupon_codigo", row[21]); // PENDIENTE_DUO_CHIC
            compra.put("metodo_pago", metodoPorPedido.get(pedId));
            compra.put("reembolso", reembolsoPorPedido.get(pedId));
            compra.put("items", itemsPorPedido.getOrDefault(pedId, List.of()));
            compras.add(compra);
        }
        return compras;
    }

    @SuppressWarnings("unchecked")
    private Map<Long, String> cargarMetodoPagoPorPedido(List<Long> pedIds) {
        List<Object[]> rows = em.createNativeQuery("""
                SELECT DISTINCT ON (pag_ped_id) pag_ped_id, pag_metodo::text
                FROM pagos WHERE pag_ped_id IN :pedIds AND pag_estado = CAST('APPROVED' AS estado_pago)
                ORDER BY pag_ped_id, pag_id DESC
                """)
                .setParameter("pedIds", pedIds)
                .getResultList();
        Map<Long, String> map = new HashMap<>();
        for (Object[] row : rows) map.put(((Number) row[0]).longValue(), (String) row[1]);
        return map;
    }

    /** El reembolso más reciente por pedido — solo existe cuando la compra fue cancelada por el
     *  admin o el cliente devolvió el producto y el admin confirmó la recepción física. */
    @SuppressWarnings("unchecked")
    private Map<Long, Map<String, Object>> cargarReembolsoPorPedido(List<Long> pedIds) {
        List<Object[]> rows = em.createNativeQuery("""
                SELECT DISTINCT ON (ref_ped_id) ref_ped_id, ref_estado::text, ref_monto_centavos,
                       ref_error_mensaje, ref_creado_en, ref_confirmado_en
                FROM reembolsos WHERE ref_ped_id IN :pedIds
                ORDER BY ref_ped_id, ref_id DESC
                """)
                .setParameter("pedIds", pedIds)
                .getResultList();
        Map<Long, Map<String, Object>> map = new HashMap<>();
        for (Object[] row : rows) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("estado", row[1]);
            r.put("monto", ((Number) row[2]).longValue() / 100L);
            r.put("error_mensaje", row[3]);
            r.put("creado_en", row[4]);
            r.put("confirmado_en", row[5]);
            map.put(((Number) row[0]).longValue(), r);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<Long, List<Map<String, Object>>> cargarItemsPorPedido(List<Long> pedIds) {
        List<Object[]> rows = em.createNativeQuery("""
                SELECT pi_ped_id, pi_prd_id, pi_nombre_snap, pi_imagen_snap, pi_variantes_snap::text,
                       pi_precio_unitario_centavos, pi_cantidad, pi_subtotal_centavos
                FROM pedido_items WHERE pi_ped_id IN :pedIds ORDER BY pi_id ASC
                """)
                .setParameter("pedIds", pedIds)
                .getResultList();

        Map<Long, List<Map<String, Object>>> porPedido = new LinkedHashMap<>();
        for (Object[] r : rows) {
            Long pedId = ((Number) r[0]).longValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("producto_id", r[1]);
            item.put("nombre", r[2]);
            item.put("imagen", r[3]);
            item.put("variantes", fromJson((String) r[4]));
            item.put("precio", ((Number) r[5]).longValue() / 100L);
            item.put("cantidad", r[6]);
            item.put("subtotal", ((Number) r[7]).longValue() / 100L);
            porPedido.computeIfAbsent(pedId, k -> new ArrayList<>()).add(item);
        }
        return porPedido;
    }

    @SuppressWarnings("unchecked")
    private List<ItemCarrito> cargarCarritoValidado(Long usrId) {
        List<Object[]> rows = em.createNativeQuery("""
                SELECT ci.ci_prd_id, ci.ci_var_id, ci.ci_cantidad, ci.ci_precio_snap_centavos,
                       p.prd_nombre, p.prd_activo AND COALESCE(cat.cat_activo, false), v.var_talla, v.var_color,
                       COALESCE(
                           (SELECT pi_url FROM producto_imagenes
                             WHERE pi_prd_id = p.prd_id AND pi_tipo = 'imagen' AND pi_var_id = ci.ci_var_id
                             ORDER BY pi_orden ASC LIMIT 1),
                           (SELECT pi_url FROM producto_imagenes
                             WHERE pi_prd_id = p.prd_id AND pi_tipo = 'imagen'
                             ORDER BY pi_orden ASC LIMIT 1)
                       ) AS imagen,
                       COALESCE(
                           v.var_stock,
                           (SELECT COALESCE(SUM(var_stock), 0) FROM variantes
                             WHERE var_prd_id = p.prd_id AND var_activo = true)
                       ) AS stock_disponible
                FROM carrito_items ci
                JOIN carritos c ON c.car_id = ci.ci_car_id
                JOIN productos p ON p.prd_id = ci.ci_prd_id
                LEFT JOIN categorias cat ON cat.cat_id = p.prd_cat_id
                LEFT JOIN variantes v ON v.var_id = ci.ci_var_id
                WHERE c.car_usr_id = :usrId
                ORDER BY ci.ci_agregado_en ASC
                """)
                .setParameter("usrId", usrId)
                .getResultList();

        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El carrito está vacío");
        }

        List<ItemCarrito> items = new ArrayList<>();
        for (Object[] r : rows) {
            Long prdId = ((Number) r[0]).longValue();
            Long varId = r[1] != null ? ((Number) r[1]).longValue() : null;
            int cantidad = ((Number) r[2]).intValue();
            long precio = ((Number) r[3]).longValue();
            String nombre = (String) r[4];
            boolean activo = Boolean.TRUE.equals(r[5]);
            String talla = (String) r[6];
            String color = (String) r[7];
            String imagen = (String) r[8];
            int stockDisponible = ((Number) r[9]).intValue();

            if (!activo) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El producto \"" + nombre + "\" ya no está disponible");
            }
            if (stockDisponible < cantidad) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "No hay suficiente stock de \"" + nombre + "\" (disponible: " + stockDisponible + ")");
            }

            items.add(new ItemCarrito(prdId, varId, cantidad, precio, nombre, imagen, talla, color));
        }
        return items;
    }

    // ── Dirección de envío ───────────────────────────────────────────────────

    private Map<String, Object> resolverDireccion(Long usrId, Long tndId, Long direccionId,
                                                    ClienteDireccionRequest inline, String envioModo) {
        Map<String, Object> resultado;
        if (direccionId != null) {
            Object[] row;
            try {
                row = (Object[]) em.createNativeQuery("""
                        SELECT cd_direccion, cd_complemento, cd_departamento, cd_municipio,
                               cd_barrio, cd_apartamento, cd_contacto_nombre, cd_contacto_telefono, cd_codigo_postal
                        FROM clientes_direcciones
                        WHERE cd_id = :id AND cd_usr_id = :usrId AND cd_tnd_id = :tndId
                        """)
                        .setParameter("id", direccionId)
                        .setParameter("usrId", usrId)
                        .setParameter("tndId", tndId)
                        .getSingleResult();
            } catch (NoResultException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Dirección no encontrada");
            }
            resultado = direccionMap((String) row[0], (String) row[1], (String) row[2], (String) row[3],
                    (String) row[4], (String) row[5], (String) row[6], (String) row[7], (String) row[8]);
        } else if (inline != null && inline.direccion() != null && !inline.direccion().isBlank()) {
            resultado = direccionMap(inline.direccion(), inline.complemento(), inline.departamento(),
                    inline.municipio(), inline.barrio(), inline.apartamento(),
                    inline.contactoNombre(), inline.contactoTelefono(), inline.codigoPostal());
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Debes indicar una dirección de envío");
        }

        // PLAN_INTEGRACION_ENVIA.md, Fase 3 — una tienda en modo 'envia' necesita estos campos
        // completos sí o sí para poder calcular el precio real (una dirección guardada antes de
        // que la tienda activara este modo, o llenada a medias, no debe llegar hasta acá sin que
        // se note). contra_entrega/fijo no lo necesitan y no se ven afectados.
        if ("envia".equals(envioModo)) {
            validarDireccionParaEnvia(resultado);
        }
        return resultado;
    }

    private static final List<String> CAMPOS_ENVIA = List.of(
            "direccion", "municipio", "departamento", "codigo_postal", "contacto_nombre", "contacto_telefono");

    private void validarDireccionParaEnvia(Map<String, Object> direccion) {
        List<String> faltantes = CAMPOS_ENVIA.stream()
                .filter(campo -> {
                    Object valor = direccion.get(campo);
                    return valor == null || String.valueOf(valor).isBlank();
                })
                .toList();
        if (!faltantes.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Esta tienda calcula el envío real — completa en tu dirección: " + String.join(", ", faltantes));
        }

        // Misma validación de ColombiaGeoService que TiendaClientePerfilService.addDireccion —
        // acá hace falta aparte porque una dirección inline (sin direccionId) nunca pasa por ese
        // servicio, y una guardada antes de que este catálogo existiera tampoco quedó validada.
        String departamento = String.valueOf(direccion.get("departamento"));
        String municipio = String.valueOf(direccion.get("municipio"));
        if (!geoService.esDepartamentoValido(departamento)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El departamento \"" + departamento + "\" no es válido");
        }
        if (!geoService.esMunicipioValido(departamento, municipio)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El municipio \"" + municipio + "\" no pertenece a " + departamento);
        }
    }

    private Map<String, Object> direccionMap(String direccion, String complemento, String departamento,
                                              String municipio, String barrio, String apartamento,
                                              String contactoNombre, String contactoTelefono, String codigoPostal) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("direccion", direccion);
        m.put("complemento", complemento);
        m.put("departamento", departamento);
        m.put("municipio", municipio);
        m.put("barrio", barrio);
        m.put("apartamento", apartamento);
        m.put("contacto_nombre", contactoNombre);
        m.put("contacto_telefono", contactoTelefono);
        // PLAN_INTEGRACION_ENVIA.md, Fase 3/4 — necesario para generar la guía real más adelante.
        m.put("codigo_postal", codigoPostal);
        return m;
    }

    // ── Número de pedido ─────────────────────────────────────────────────────

    private String generarNumeroUnico() {
        for (int i = 0; i < 5; i++) {
            String candidato = "PED" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)
                    + "-" + String.format("%04d", RANDOM.nextInt(10_000));
            Number count = (Number) em.createNativeQuery("SELECT COUNT(*) FROM pedidos WHERE ped_numero = :n")
                    .setParameter("n", candidato)
                    .getSingleResult();
            if (count.longValue() == 0) return candidato;
        }
        throw new IllegalStateException("No se pudo generar un número de pedido único");
    }

    /** Corrección de auditoría (2026-09-01): congela en el pedido EXACTAMENTE lo que se cotizó
     *  (paquetes con su peso/dimensiones ya resueltas, transportadora, servicio y precio) — sin
     *  esto, generar la guía real más tarde recalculaba el paquete desde el producto/empaque
     *  ACTUALES, que pudieron cambiar o borrarse desde la compra, y no quedaba ningún rastro de
     *  qué se le prometió al cliente. Ver Pedido.envioCotizacionSnapshot / EnvioGuiaService. */
    private Map<String, Object> construirSnapshotCotizacion(CotizacionParaCongelar cotizacion) {
        List<Map<String, Object>> paquetes = cotizacion.paquetes().stream()
                .map(this::paqueteAMapa)
                .toList();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("paquetes", paquetes);
        snapshot.put("transportadora", cotizacion.respuesta().transportadora());
        snapshot.put("servicio_codigo", cotizacion.respuesta().servicioCodigo());
        snapshot.put("servicio_descripcion", cotizacion.respuesta().servicio());
        snapshot.put("precio_centavos", cotizacion.respuesta().precioCentavos());
        snapshot.put("estimado", cotizacion.respuesta().estimado());
        snapshot.put("cotizado_en", java.time.OffsetDateTime.now().toString());
        return snapshot;
    }

    private Map<String, Object> paqueteAMapa(PaqueteCalculado p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("empaque_id", p.empaqueId());
        m.put("empaque_nombre", p.empaqueNombre());
        m.put("cantidad", p.cantidad());
        m.put("peso_gramos_por_unidad", p.pesoGramosPorUnidad());
        m.put("largo_cm", p.largoCm());
        m.put("ancho_cm", p.anchoCm());
        m.put("alto_cm", p.altoCm());
        return m;
    }

    private String toJson(Map<String, Object> data) {
        try {
            return objectMapper.writeValueAsString(data != null ? data : Map.of());
        } catch (Exception e) {
            log.warn("No se pudo serializar JSON de pedido: {}", e.getMessage());
            return "{}";
        }
    }

    /** Convierte el texto de una columna jsonb (leída con ::text) a un mapa navegable,
     *  en vez de dejarlo como string plano en la respuesta al frontend. */
    private Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("No se pudo parsear JSON de pedido: {}", e.getMessage());
            return Map.of();
        }
    }
}
