# HKO-V

Repositorio de extensiones multimedia para **HKO-Videos**.

HKO-V reúne fuentes cuyo contenido principal puede reproducirse como video: anime, películas, series, plataformas de video y galerías multimedia.

## Compatibilidad

- Destino: HKO-Videos.
- No se publicarán builds destinados a Mihon oficial ni a HKO-Mihon.
- Las extensiones que incorporen reproducción utilizarán la API multimedia de HKO-Videos cuando corresponda.

## Extensiones

| Extensión | Contenido | Estado |
| --- | --- | --- |
| EroMe | Galerías e imágenes | En migración |
| EroMe Videos | Videos y álbumes multimedia | En migración |

## Organización

Las extensiones se mantienen como módulos independientes dentro de `src/es/`. Cada módulo tendrá su propio código, versión y proceso de compilación.

## Principios del proyecto

- Mantener separadas las extensiones de imágenes y de video cuando sus funciones lo requieran.
- No retirar las versiones publicadas hasta verificar la nueva instalación.
- Probar compilación, compatibilidad con HKO-Videos, reproducción y descargas antes de publicar una actualización.

## Aviso

HKO-V no aloja contenido multimedia. Las extensiones acceden a los sitios de origen y dependen de su disponibilidad y condiciones de uso.
