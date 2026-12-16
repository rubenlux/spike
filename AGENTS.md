# REGLAS DE PROYECTO SPIKER (AGENTS.md)

Este archivo se carga automáticamente en todas las sesiones y subagentes que interactúan con el repositorio de Spiker.

---

## 1. FUENTES DE VERDAD OBLIGATORIAS

Antes de realizar cualquier análisis, propuesta, modificación de código o ejecución de pruebas, es **OBLIGATORIO** consultar:

1. **Protocolo Maestro de Ingeniería:** [`docs/engineering/ENGINEERING_PROTOCOL.md`](file:///c:/Users/ruben/Documents/Mis-Proyectos/spike/docs/engineering/ENGINEERING_PROTOCOL.md)
   - Procedimiento de cambio obligatorio (diagnóstico previo, evidencia, alcance mínimo, diff y pruebas).
   - Prohibición estricta de parches a ciegas, silenciamiento de excepciones y refactorizaciones no autorizadas.
   - Prohibición absoluta de operaciones Git destructivas (`reset`, `revert`, `clean`, `restore`) y de commits/staging sin autorización expresa.
   - Rigor en pruebas: no declarar éxito sin evidencia real de salida de comandos.

2. **Memoria y Estado Técnico del Proyecto:** [`docs/engineering/PROJECT_STATE.md`](file:///c:/Users/ruben/Documents/Mis-Proyectos/spike/docs/engineering/PROJECT_STATE.md)
   - Estado de especificaciones normativas (SPEC-001 a SPEC-012).
   - Inventario de hallazgos abiertos (DEF-SEC-01 a DEF-SEC-07).
   - Estado de la tarea en curso y regla estricta de **un solo defecto por tarea autorizada**.

---

## 2. INVARIANTES INNEGOCIABLES DEL SISTEMA

1. **Operación Zero-Internet:** Spiker funciona sin internet, servidores ni infraestructura externa.
2. **Transporte Físico:** Utiliza exclusivamente Bluetooth Low Energy y Wi-Fi Direct conforme a especificaciones.
3. **Desarrollo Spec-Driven:** Las especificaciones normativas y los contratos de interfaces priman sobre el código. Prohibido alterar especificaciones para acomodar código defectuoso.
4. **Identidad Válida ≠ Identidad Confiable:** Una identidad validada criptográficamente califica solo como `OBSERVED`. Requiere verificación humana fuera de banda (ceremonia SAS) para transicionar a `TRUSTED`.
5. **DEFAULT DENY:** La autorización en el plano de datos y recursos deniega por defecto todo acceso que no cuente con grant explícito y estado de confianza requerido.
6. **Bloqueo en CONTROL_ONLY:** Ningún payload de aplicación puede ser transmitido en claro por un canal de control ni en estados no activos (`HYBRID_ACTIVE`).
7. **Transporte Conectado ≠ Enlace Seguro:** Un socket o conexión física abierta no es equivalente a un transporte autenticado, vinculado criptográficamente y formalmente activado.
8. **Alcance de Pruebas:** El Self-Test o las pruebas simuladas en memoria dentro de la JVM no demuestran ni validan la comunicación física entre dos teléfonos reales.
9. **Derecho y Deber de Discrepancia:** Ante cualquier inconsistencia técnica o instrucción con riesgos de regresión, presentar objeción técnica con evidencia formal antes de actuar.

---

## 3. ESTADOS DE CIERRE

Toda tarea debe concluir con un dictamen unívoco: **COMPLETADO**, **INCOMPLETO** o **BLOQUEADO**, deteniéndose a la espera de autorización antes de proceder con nuevas modificaciones.
