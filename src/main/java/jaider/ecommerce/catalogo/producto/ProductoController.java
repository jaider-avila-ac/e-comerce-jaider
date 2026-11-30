package jaider.ecommerce.catalogo.producto;

import jaider.ecommerce.shared.dto.PageResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/productos")
@RequiredArgsConstructor
public class ProductoController {

    private final ProductoService service;

    @GetMapping
    public PageResponse<ProductoResponse> getAll(
            @RequestParam(required = false) Long catId,
            @RequestParam(required = false) Boolean activo,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "fecha") String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.search(catId, activo, q, sort, page, size);
    }

    @GetMapping("/{idOrSlug}")
    public ProductoResponse getById(@PathVariable String idOrSlug) {
        return service.getById(idOrSlug);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ProductoResponse create(@RequestBody ProductoRequest req) {
        return service.create(req);
    }

    @PutMapping("/{id}")
    public ProductoResponse update(@PathVariable Long id, @RequestBody ProductoRequest req) {
        return service.update(id, req);
    }

    // Se consulta antes de confirmar el borrado — el admin panel muestra un aviso con estos
    // números para que quien borra sea consciente de qué más se va (reseñas y preguntas se
    // borran en cascada junto con el producto; los pedidos NUNCA se ven afectados, ver
    // ProductoService.impactoEliminacion).
    @GetMapping("/{id}/impacto-eliminacion")
    public ImpactoEliminacionResponse impactoEliminacion(@PathVariable Long id) {
        return service.impactoEliminacion(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        service.delete(id);
    }
}
