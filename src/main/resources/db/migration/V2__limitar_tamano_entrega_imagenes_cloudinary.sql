-- Agrega el límite de tamaño (c_limit 2000 px) a la URL de entrega de las imágenes de Cloudinary
-- ya guardadas. Las nuevas ya salen así (CloudinaryService.TRANSFORMACION_ENTREGA).
--
-- Motivo: imágenes subidas antes del límite de subida (ej. un banner de 9051x3397) se convertían
-- a PNG para Safari de macOS 10.15 o anterior (sin WebP), pasaban de 10 MB y Cloudinary respondía
-- 400: la imagen no se veía en esas Mac. Con el límite, la conversión siempre es liviana.
--
-- Cubre los dos formatos anteriores: con "f_auto,q_auto/" y sin ninguna transformación.
-- Solo toca imágenes (/image/upload/), nunca videos. Se puede ejecutar más de una vez.
-- Ejecutar con el usuario dueño de las tablas (RLS no filtra al dueño salvo FORCE ROW LEVEL SECURITY).

BEGIN;

UPDATE banners SET ban_url = regexp_replace(ban_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE ban_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND ban_url NOT LIKE '%,c_limit,%';

UPDATE categorias SET cat_imagen_url = regexp_replace(cat_imagen_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE cat_imagen_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND cat_imagen_url NOT LIKE '%,c_limit,%';

UPDATE colecciones SET col_imagen_url = regexp_replace(col_imagen_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE col_imagen_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND col_imagen_url NOT LIKE '%,c_limit,%';

UPDATE producto_imagenes SET pi_url = regexp_replace(pi_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE pi_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND pi_url NOT LIKE '%,c_limit,%';

UPDATE pedido_items SET pi_imagen_snap = regexp_replace(pi_imagen_snap, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE pi_imagen_snap LIKE 'https://res.cloudinary.com/%/image/upload/%' AND pi_imagen_snap NOT LIKE '%,c_limit,%';

UPDATE notificaciones SET ntf_imagen_url = regexp_replace(ntf_imagen_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE ntf_imagen_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND ntf_imagen_url NOT LIKE '%,c_limit,%';

UPDATE solicitud_devolucion_fotos SET sdf_url = regexp_replace(sdf_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE sdf_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND sdf_url NOT LIKE '%,c_limit,%';

UPDATE tiendas SET tnd_logo_url = regexp_replace(tnd_logo_url, '/image/upload/(f_auto,q_auto/)?(v[0-9]+/)', '/image/upload/f_auto,q_auto,c_limit,w_2000,h_2000/\2')
 WHERE tnd_logo_url LIKE 'https://res.cloudinary.com/%/image/upload/%' AND tnd_logo_url NOT LIKE '%,c_limit,%';

COMMIT;
