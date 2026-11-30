package jaider.ecommerce.catalogo.carrito;

import jakarta.persistence.EntityManager;
import jakarta.persistence.NoResultException;
import jakarta.persistence.PersistenceContext;
import jaider.ecommerce.shared.TenantSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class CarritoService {

    private final TenantSupport tenantSupport;

    @PersistenceContext
    private EntityManager em;

    @Transactional
    public Map<String, Object> getCarrito(Long usrId, Long tndId) {
        tenantSupport.requireTenant(em);
        Long carId = ensureCarrito(usrId);
        return buildCarrito(carId, tndId);
    }

    @Transactional
    public Map<String, Object> addItem(Long usrId, Long tndId, Long prdId, String talla, String color, int cantidad) {
        tenantSupport.requireTenant(em);
        Long carId = ensureCarrito(usrId);
        Long varId = resolveVarId(prdId, talla, color);

        Object[] prd;
        try {
            // cat_activo también cuenta: una categoría desactivada retira sus productos de la
            // venta igual que si cada uno se hubiera desactivado uno por uno (ver
            // PublicCatalogService.getProductoByIdOrSlug, mismo criterio).
            prd = (Object[]) em.createNativeQuery("""
                SELECT COALESCE(p.prd_precio_descuento_centavos, p.prd_precio_centavos),
                       p.prd_activo AND COALESCE(c.cat_activo, false)
                FROM productos p LEFT JOIN categorias c ON c.cat_id = p.prd_cat_id
                WHERE p.prd_id = :prdId
                """)
                .setParameter("prdId", prdId)
                .getSingleResult();
        } catch (NoResultException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Producto no encontrado");
        }
        if (!Boolean.TRUE.equals(prd[1])) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Producto no disponible");
        }
        long precioCentavos = ((Number) prd[0]).longValue();

        // Validación server-side de stock — sin esto, llamar el endpoint directo (sin pasar por
        // la UI, que ya bloquea "agotado") permitía agregar cualquier cantidad de un producto
        // sin existencias. Cuenta lo que ya está en el carrito para esta misma combinación
        // producto+variante, porque el INSERT de abajo es un upsert que suma cantidades.
        Number stockNum = varId != null
                ? (Number) em.createNativeQuery("SELECT var_stock FROM variantes WHERE var_id = :varId")
                        .setParameter("varId", varId).getSingleResult()
                : (Number) em.createNativeQuery(
                        "SELECT COALESCE(SUM(var_stock), 0) FROM variantes WHERE var_prd_id = :prdId AND var_activo = true")
                        .setParameter("prdId", prdId).getSingleResult();
        int stockDisponible = stockNum != null ? stockNum.intValue() : 0;

        List<?> enCarrito = em.createNativeQuery("""
            SELECT ci_cantidad FROM carrito_items
            WHERE ci_car_id = :carId AND ci_prd_id = :prdId
              AND COALESCE(ci_var_id, 0::bigint) = COALESCE(CAST(:varId AS BIGINT), 0::bigint)
            """)
            .setParameter("carId", carId)
            .setParameter("prdId", prdId)
            .setParameter("varId", varId)
            .getResultList();
        int yaEnCarrito = enCarrito.isEmpty() ? 0 : ((Number) enCarrito.get(0)).intValue();

        if (yaEnCarrito + cantidad > stockDisponible) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "No hay suficiente stock disponible (disponible: " + stockDisponible + ")");
        }

        em.createNativeQuery("""
            INSERT INTO carrito_items (ci_car_id, ci_prd_id, ci_var_id, ci_cantidad, ci_precio_snap_centavos)
            VALUES (:carId, :prdId, :varId, :cantidad, :precio)
            ON CONFLICT (ci_car_id, ci_prd_id, COALESCE(ci_var_id, 0::bigint)) DO UPDATE SET
                ci_cantidad = carrito_items.ci_cantidad + EXCLUDED.ci_cantidad,
                ci_precio_snap_centavos = EXCLUDED.ci_precio_snap_centavos
            """)
            .setParameter("carId", carId)
            .setParameter("prdId", prdId)
            .setParameter("varId", varId)
            .setParameter("cantidad", cantidad)
            .setParameter("precio", precioCentavos)
            .executeUpdate();

        return buildCarrito(carId, tndId);
    }

    @Transactional
    public Map<String, Object> updateItem(Long usrId, Long tndId, Long itemId, int cantidad) {
        tenantSupport.requireTenant(em);
        Long carId = ensureCarrito(usrId);

        if (cantidad <= 0) {
            em.createNativeQuery("DELETE FROM carrito_items WHERE ci_id = :id AND ci_car_id = :carId")
                .setParameter("id", itemId)
                .setParameter("carId", carId)
                .executeUpdate();
        } else {
            // El PUT era absoluto (así que un reintento literal converge solo) pero no revalidaba
            // stock — se podía poner cualquier cantidad vía API directa aunque superara lo
            // disponible (señalado en CUARTA_AUDITORIA_FUNCIONAL_E_IDEMPOTENCIA.md §4). Mismo
            // chequeo que ya hace addItem, aplicado también aquí antes del UPDATE.
            List<?> item = em.createNativeQuery("""
                SELECT ci_prd_id, ci_var_id FROM carrito_items WHERE ci_id = :id AND ci_car_id = :carId
                """)
                .setParameter("id", itemId)
                .setParameter("carId", carId)
                .getResultList();
            if (item.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ítem no encontrado");
            }
            Object[] row = (Object[]) item.get(0);
            Long prdId = ((Number) row[0]).longValue();
            Long varId = row[1] != null ? ((Number) row[1]).longValue() : null;

            Number stockNum = varId != null
                    ? (Number) em.createNativeQuery("SELECT var_stock FROM variantes WHERE var_id = :varId")
                            .setParameter("varId", varId).getSingleResult()
                    : (Number) em.createNativeQuery(
                            "SELECT COALESCE(SUM(var_stock), 0) FROM variantes WHERE var_prd_id = :prdId AND var_activo = true")
                            .setParameter("prdId", prdId).getSingleResult();
            int stockDisponible = stockNum != null ? stockNum.intValue() : 0;
            if (cantidad > stockDisponible) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "No hay suficiente stock disponible (disponible: " + stockDisponible + ")");
            }

            em.createNativeQuery("""
                UPDATE carrito_items SET ci_cantidad = :cantidad
                WHERE ci_id = :id AND ci_car_id = :carId
                """)
                .setParameter("cantidad", cantidad)
                .setParameter("id", itemId)
                .setParameter("carId", carId)
                .executeUpdate();
        }
        return buildCarrito(carId, tndId);
    }

    @Transactional
    public Map<String, Object> removeItem(Long usrId, Long tndId, Long itemId) {
        tenantSupport.requireTenant(em);
        Long carId = ensureCarrito(usrId);

        int deleted = em.createNativeQuery("DELETE FROM carrito_items WHERE ci_id = :id AND ci_car_id = :carId")
            .setParameter("id", itemId)
            .setParameter("carId", carId)
            .executeUpdate();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ítem no encontrado");
        }
        return buildCarrito(carId, tndId);
    }

    @Transactional
    public Map<String, Object> clear(Long usrId, Long tndId) {
        tenantSupport.requireTenant(em);
        Long carId = ensureCarrito(usrId);
        em.createNativeQuery("DELETE FROM carrito_items WHERE ci_car_id = :carId")
            .setParameter("carId", carId)
            .executeUpdate();
        return buildCarrito(carId, tndId);
    }

    private Long ensureCarrito(Long usrId) {
        em.createNativeQuery("""
            INSERT INTO carritos (car_usr_id) VALUES (:usrId)
            ON CONFLICT (car_usr_id) DO NOTHING
            """)
            .setParameter("usrId", usrId)
            .executeUpdate();

        return ((Number) em.createNativeQuery("SELECT car_id FROM carritos WHERE car_usr_id = :usrId")
            .setParameter("usrId", usrId)
            .getSingleResult()).longValue();
    }

    private Long resolveVarId(Long prdId, String talla, String color) {
        boolean sinTalla = talla == null || talla.isBlank();
        boolean sinColor = color == null || color.isBlank();
        if (sinTalla && sinColor) return null;

        StringBuilder sql = new StringBuilder(
            "SELECT var_id FROM variantes WHERE var_prd_id = :prdId AND var_activo = true");
        if (!sinTalla) sql.append(" AND var_talla = :talla");
        if (!sinColor) sql.append(" AND var_color = :color");
        sql.append(" ORDER BY var_id ASC LIMIT 1");

        var query = em.createNativeQuery(sql.toString()).setParameter("prdId", prdId);
        if (!sinTalla) query.setParameter("talla", talla);
        if (!sinColor) query.setParameter("color", color);

        List<?> rows = query.getResultList();
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La variante seleccionada no existe");
        }
        return ((Number) rows.get(0)).longValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildCarrito(Long carId, Long tndId) {
        List<Object[]> rows = em.createNativeQuery("""
            SELECT ci.ci_id, ci.ci_prd_id, ci.ci_cantidad, ci.ci_precio_snap_centavos,
                   p.prd_nombre, p.prd_activo AND COALESCE(c.cat_activo, false), p.prd_slug,
                   v.var_talla, v.var_color,
                   p.prd_ficha_tecnica ->> 'marca' AS marca,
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
            JOIN productos p ON p.prd_id = ci.ci_prd_id
            LEFT JOIN categorias c ON c.cat_id = p.prd_cat_id
            LEFT JOIN variantes v ON v.var_id = ci.ci_var_id
            WHERE ci.ci_car_id = :carId
            ORDER BY ci.ci_agregado_en ASC
            """)
            .setParameter("carId", carId)
            .getResultList();

        List<Map<String, Object>> items = new ArrayList<>();
        long total = 0;
        int count = 0;
        for (Object[] r : rows) {
            long precioCentavos = ((Number) r[3]).longValue();
            long precio = precioCentavos / 100L;
            int cantidad = ((Number) r[2]).intValue();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", ((Number) r[0]).longValue());
            item.put("producto_id", ((Number) r[1]).longValue());
            item.put("cantidad", cantidad);
            item.put("precio", precio);
            item.put("subtotal", precio * cantidad);
            item.put("nombre", r[4]);
            item.put("producto_activo", r[5]);
            item.put("slug", r[6]);
            item.put("talla", r[7]);
            item.put("color", r[8]);
            item.put("marca", r[9]);
            item.put("imagen", r[10]);
            item.put("stock_disponible", r[11] != null ? ((Number) r[11]).intValue() : 0);
            items.add(item);

            total += precio * cantidad;
            count += cantidad;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("count", count);
        result.put("total", total);
        Object[] envioConfig = (Object[]) em.createNativeQuery("""
                SELECT tnd_envio_modo, tnd_envio_gratis_activo, tnd_envio_gratis_desde_centavos, tnd_envio_costo_centavos
                FROM tiendas WHERE tnd_id = :tndId
                """)
                .setParameter("tndId", tndId)
                .getSingleResult();
        boolean modoContraEntrega = "contra_entrega".equals(envioConfig[0]);
        // El mínimo para envío gratis aplica en TODOS los modos, incluido "contra entrega": ahí el
        // envío nunca se cobra en el checkout (el cliente le paga al transportador al recibir),
        // pero si el carrito alcanza el mínimo la tienda asume ese costo y el cliente no paga
        // nada al recibir — por eso "envio_contra_entrega" solo es true mientras NO se alcance.
        boolean envioGratisActivo = Boolean.TRUE.equals(envioConfig[1]);
        long envioGratisDesde = ((Number) envioConfig[2]).longValue() / 100L;
        long envioCosto = ((Number) envioConfig[3]).longValue() / 100L;
        boolean envioGratisAlcanzado = envioGratisActivo && total >= envioGratisDesde;
        boolean envioContraEntrega = modoContraEntrega && !envioGratisAlcanzado;
        long envio = modoContraEntrega || envioGratisAlcanzado ? 0L : envioCosto;
        long faltanteEnvioGratis = envioGratisActivo ? Math.max(0L, envioGratisDesde - total) : 0L;
        int progresoEnvioGratis = envioGratisActivo && envioGratisDesde > 0
                ? (int) Math.min(100L, total * 100L / envioGratisDesde)
                : 0;
        result.put("envio", envio);
        result.put("total_con_envio", total + envio);
        result.put("envio_contra_entrega", envioContraEntrega);
        result.put("envio_gratis_activo", envioGratisActivo);
        result.put("envio_gratis_desde", envioGratisDesde);
        result.put("envio_gratis_alcanzado", envioGratisAlcanzado);
        result.put("faltante_envio_gratis", faltanteEnvioGratis);
        result.put("progreso_envio_gratis", progresoEnvioGratis);
        return result;
    }

    @Transactional(readOnly = true)
    public List<ValidarItemResult> validar(List<ValidarCarritoRequest.Item> items) {
        tenantSupport.requireTenant(em);

        List<ValidarItemResult> result = new ArrayList<>();

        for (ValidarCarritoRequest.Item item : items) {
            // Verificar si el producto existe, está activo y su categoría también lo está (RLS
            // filtra por tenant) — una categoría desactivada retira sus productos de la venta
            // igual que si cada uno se hubiera desactivado uno por uno (ver también
            // PublicCatalogService.getProductoByIdOrSlug y addItem, mismo criterio).
            @SuppressWarnings("unchecked")
            List<Object> prdRows = em.createNativeQuery(
                    "SELECT p.prd_activo AND COALESCE(c.cat_activo, false) " +
                    "FROM productos p LEFT JOIN categorias c ON c.cat_id = p.prd_cat_id " +
                    "WHERE p.prd_id = :id"
            ).setParameter("id", item.productId()).getResultList();
            Boolean productoActivo = prdRows.isEmpty() ? null : (Boolean) prdRows.get(0);

            if (productoActivo == null) {
                // Producto eliminado o no pertenece a este tenant
                result.add(new ValidarItemResult(item.productId(), item.talla(), item.color(), 0, false));
                continue;
            }

            // Stock disponible para la combinación talla+color solicitada
            // Construir query dinámicamente para evitar el problema de NULL sin tipo en PostgreSQL
            StringBuilder sql = new StringBuilder(
                    "SELECT COALESCE(SUM(var_stock), 0) FROM variantes " +
                    "WHERE var_prd_id = :prdId AND var_activo = true"
            );
            if (item.talla() != null) sql.append(" AND var_talla = :talla");
            if (item.color() != null) sql.append(" AND var_color = :color");

            var stockQuery = em.createNativeQuery(sql.toString())
                    .setParameter("prdId", item.productId());
            if (item.talla() != null) stockQuery.setParameter("talla", item.talla());
            if (item.color() != null) stockQuery.setParameter("color", item.color());

            Number stock = (Number) stockQuery.getSingleResult();

            result.add(new ValidarItemResult(
                    item.productId(),
                    item.talla(),
                    item.color(),
                    stock != null ? stock.intValue() : 0,
                    productoActivo
            ));
        }

        return result;
    }
}
