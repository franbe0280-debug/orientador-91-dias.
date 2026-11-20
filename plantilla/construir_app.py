#!/usr/bin/env python3
"""Construye la app de estudio del concurso a partir de la plantilla.

Uso: python3 construir_app.py config.json dias.json carpeta_salida

config.json: {"titulo","subtitulo","inicio":"AAAA-MM-DD","clave","semanas":[13 nombres],
              "tipos":[orden de tipos en Progreso],"nota_progreso"}
dias.json:   [{"d":1,"tema":...,"lectura":{"titulo","fuente","texto"},
               "qs":[{"t":tipo,"q":enunciado,"o":[4 opciones],"a":0-3,"e":explicación}, ...]}]

Salida:
  carpeta_salida/sin_conexion/index.html  un solo archivo con los datos dentro (GitHub Pages o uso sin internet)
  carpeta_salida/en_linea/index.html + curso.json  (artifact de Claude)
"""
import json, os, sys

aqui = os.path.dirname(os.path.abspath(__file__))
cfg = json.load(open(sys.argv[1], encoding="utf-8"))
dias = json.load(open(sys.argv[2], encoding="utf-8"))
out = sys.argv[3]
t = open(os.path.join(aqui, "plantilla.html"), encoding="utf-8").read()
t = t.replace("__TITLE__", cfg.get("titulo", "Curso"))
datos = {"config": cfg, "dias": dias}
js = json.dumps(datos, ensure_ascii=False, separators=(",", ":")).replace("</", "<\\/")
for sub in ("sin_conexion", "en_linea"):
    os.makedirs(os.path.join(out, sub), exist_ok=True)
open(os.path.join(out, "sin_conexion", "index.html"), "w", encoding="utf-8").write(t.replace("__DATA__", js))
open(os.path.join(out, "en_linea", "index.html"), "w", encoding="utf-8").write(t.replace("__DATA__", ""))
json.dump(datos, open(os.path.join(out, "en_linea", "curso.json"), "w", encoding="utf-8"), ensure_ascii=False)
print("listo:", len(dias), "días,", sum(len(d["qs"]) for d in dias), "preguntas")
