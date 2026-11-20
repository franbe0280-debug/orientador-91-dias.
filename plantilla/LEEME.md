# Plantilla de la app de estudio para el concurso docente

- `plantilla.html`: la app (Día, Lecturas, Repaso, Errores, Progreso). Los datos van en `__DATA__` y el título en `__TITLE__`.
- `construir_app.py config.json dias.json salida`: genera `salida/sin_conexion/index.html` (un solo archivo, sirve para GitHub Pages y sin internet) y `salida/en_linea/` (index.html + curso.json).
- `validar_banco.py dias.json`: revisa estructura, letras citadas en las explicaciones, pista de longitud y palabras de estilo.
- `ejemplo_config_orientador.json`: configuración del curso de docente orientador.

Cada curso se publica en una carpeta propia de este repositorio; la raíz es el curso de docente orientador.
