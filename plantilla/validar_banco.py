#!/usr/bin/env python3
"""Valida dias.json: estructura, posiciones de la respuesta y pista de longitud.
Uso: python3 validar_banco.py dias.json"""
import json, sys, collections, re
d = json.load(open(sys.argv[1], encoding="utf-8"))
err = []; avisos = []; larga = 0; tot = 0; pos = collections.Counter(); tipos = collections.Counter()
vetadas = ["crucial", "fundamental", "clave", "legado", "panorama", "fomentar", "potenciar",
           "profundizar", "vibrante", "entramado", "testimonio de", "no solo", "—"]
for x in d:
    if len(x["lectura"]["texto"].split()) < 250: err.append(f"día {x['d']}: lectura corta")
    for i, q in enumerate(x["qs"]):
        tot += 1; tipos[q["t"]] += 1; pos[q["a"]] += 1
        if len(q["o"]) != 4 or q["a"] not in range(4): err.append(f"{x['d']}.{i}: opciones o respuesta")
        if len(set(q["o"])) != 4: err.append(f"{x['d']}.{i}: opciones repetidas")
        if re.search(r"\b(opci[oó]n|literal|la) [ABCD]\b", q["e"]): err.append(f"{x['d']}.{i}: la explicación cita una letra")
        ls = [len(o) for o in q["o"]]
        if ls[q["a"]] == max(ls) and ls.count(max(ls)) == 1 and max(ls) >= 25:
            larga += 1
            otras = max(l for j, l in enumerate(ls) if j != q["a"])
            if ls[q["a"]] > otras * 1.25: err.append(f"{x['d']}.{i}: correcta mucho más larga ({ls[q['a']]} vs {otras})")
    texto = json.dumps(x, ensure_ascii=False).lower()
    for legal in ("derechos fundamentales", "derecho fundamental", "áreas obligatorias y fundamentales", "áreas fundamentales", "área fundamental"):
        texto = texto.replace(legal, "")
    for v in vetadas:
        if re.search(r"\b" + re.escape(v) + r"\b" if v[0].isalpha() else re.escape(v), texto):
            avisos.append(f"día {x['d']}: revisar «{v}»")
print(f"{len(d)} días, {tot} preguntas; correcta más larga: {larga} ({larga*100//max(tot,1)} %)")
print("posiciones:", dict(sorted(pos.items())), "tipos:", dict(tipos))
print("\n".join(err) if err else "sin errores")
if avisos: print("avisos de estilo:\n" + "\n".join(avisos))
