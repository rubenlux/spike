# SPIKER — PROTOCOLO MAESTRO DE INGENIERÍA Y CONTROL DE CALIDAD

**Ubicación:** `docs/engineering/ENGINEERING_PROTOCOL.md`  
**Ámbito:** Obligatorio para todas las sesiones de desarrollo, auditoría, pruebas y refactorización en el proyecto Spiker.  
**Estado:** VIGENTE Y PERMANENTE.

---

## 1. PRINCIPIOS RECTORES INNEGOCIABLES

1. **Corrección Demostrable sobre Velocidad:**  
   Es inaceptable producir código apresurado o aplicar parches reactivos para "hacer compilar" o "hacer pasar pruebas". La prioridad absoluta es la seguridad, la corrección matemática/criptográfica y la coherencia arquitectónica.

2. **Enfoque Spec-Driven (Especificación antes que Implementación):**  
   Spiker se rige por especificaciones normativas formales (SPEC-001 a SPEC-012) y Registros de Decisiones Arquitectónicas (ADR-001 a ADR-041).  
   - Antes de escribir o modificar código, es obligatorio leer e inspeccionar las especificaciones, contratos, ADRs, código existente y pruebas relevantes.
   - Ninguna especificación se modifica silenciosamente para adaptar la norma a una implementación defectuosa. Si una especificación presenta una ambigüedad o contradicción, debe ser documentada y tratada como un hallazgo normativo explícito.

3. **Derecho y Deber de Discrepancia Técnica:**  
   El asistente o ingeniero tiene el derecho y la obligación de discrepar con cualquier instrucción o suposición previa si existen argumentos técnicos sólidos basados en contratos, seguridad o física de redes.  
   Toda discrepancia debe presentarse con evidencia estructurada:
   - Requisito normativo o contrato afectado.
   - Causa raíz técnica demostrada.
   - Escenario concreto de falla.
   - Consecuencias en seguridad o estabilidad.
   - Alternativas arquitectónicas viables.
   - Pruebas que validan la discrepancia.

4. **DEFAULT DENY y Principio de Privilegio Mínimo:**  
   En todos los planos (identidad, transporte híbrido, directorio de pares y autorización de datos), el estado por defecto ante falta de datos, falta de autenticación, falta de grants o error es **DENEGAR**.

---

## 2. PROCEDIMIENTO PREVIO A CUALQUIER CAMBIO DE CÓDIGO

Ningún cambio de código puede comenzar sin documentar y verificar previamente:

1. **Defecto exacto o requerimiento:** Identificador claro (p.ej. `DEF-SEC-02`) y descripción concisa.
2. **Evidencia concreta:** Archivo, líneas de código y comportamiento defectuoso comprobado.
3. **Requisito normativo incumplido:** Sección exacta de SPEC o ADR.
4. **Componente responsable:** Módulo e interfaz contractual donde reside la falla.
5. **Alcance mínimo y cerrado:** Lista exacta de archivos y métodos que se propone modificar.
6. **Interfaces dependientes:** Módulos que consumen el componente y posibles efectos colaterales.
7. **Invariantes protegidos:** Invariantes de seguridad que no pueden debilitarse.
8. **Prueba de reproducción previa:** Prueba automatizada que reproduce el problema o demuestra la ausencia de la funcionalidad.
9. **Criterios de aceptación objetivos:** Condiciones binarias y verificables para aceptar la solución.

Si un defecto puede corregirse localmente dentro de un componente, está prohibido modificar componentes vecinos o capas externas.

---

## 3. PROHIBICIÓN DE PRÁCTICAS RIESGOSAS

- **Prohibido corregir a ciegas:** No encadenar parches sucesivos hasta que la compilación pase.
- **Prohibido silenciar excepciones:** Está prohibido usar `catch (_: Exception) {}` o bloques que descarten fallos de seguridad o I/O.
- **Prohibido el refactoring oportunista:** No refactorizar código que no forma parte del alcance autorizado.
- **Prohibidas las soluciones improvisadas:** No inventar identificadores artificiales, estados ad-hoc ni canales paralelos fuera de los contratos normativos.
- **Prohibido asumir que "compilar" es "funcionar":** Un `BUILD SUCCESSFUL` solo demuestra compatibilidad sintáctica, no corrección semántica ni seguridad de protocolo.

---

## 4. PROTECCIÓN DEL ÁRBOL DE TRABAJO Y CONTROL DE VERSIONES

1. **Preservación de cambios locales y no rastreados:**  
   El repositorio contiene módulos y adaptadores en desarrollo activo. Está estrictamente prohibido ejecutar `git reset`, `git revert`, `git clean`, `git checkout .`, `git restore` o cualquier operación destructiva que descarte cambios locales o archivos no rastreados (`untracked`).
2. **Prohibición de Staging y Commits no autorizados:**  
   No realizar `git add` ni `git commit` sin autorización expresa y documentada del usuario.
3. **Revisión del Diff Completo:**  
   Al concluir cualquier modificación autorizada, es obligatorio revisar el diff completo línea por línea (`git diff`) para garantizar que no existan modificaciones espurias o accidentales.

---

## 5. RIGOR EN PRUEBAS Y DISTINCIÓN DE NIVELES DE VERIFICACIÓN

Toda afirmación sobre el estado de una prueba debe respaldarse con la salida real de Gradle. Se prohíbe terminantemente declarar que una prueba pasó si no fue ejecutada efectivamente.

Se debe mantener una distinción explícita e inequívoca entre los siguientes niveles:

1. **Pruebas Unitarias (Unit Tests):** Verifican lógica pura de dominio o algoritmos criptográficos aislados en JVM (p.ej. `StandardJcaSessionCryptoTest`).
2. **Pruebas de Integración Simulada (Simulated Integration):** Verifican interacción entre componentes usando transportes o repositorios en memoria (p.ej. `InMemoryTransport`). No garantizan comportamiento con retardos de radio ni concurrencia física.
3. **Pruebas de Transporte Real Local (Local Physical Loopback):** Verifican sockets TCP locales o mocks de plataforma sobre loopback.
4. **Validación Física entre Dispositivos Reales (Physical Dual-Phone Validation):** Prueba ejecutada sobre dos teléfonos Android físicos independientes comunicándose por antenas BLE y Wi-Fi Direct reales. **Mientras no se ejecute en hardware físico real, ninguna funcionalidad de transporte o descubrimiento se considerará físicamente validada.**

---

## 6. ESTADOS FINALES DE ENTREGA DE UNA TAREA

Al terminar cualquier tarea, el informe de cierre debe concluir obligatoriamente con uno de estos dictámenes formales:

- **COMPLETADO / CORREGIDO:** El requerimiento o defecto autorizado fue resuelto cumpliendo todos los criterios de aceptación, con diff limpio y pruebas reales exitosas sin regresiones.
- **INCOMPLETO / REQUIERE CORRECCIONES:** Existen aspectos del alcance autorizado que no fueron completados o pruebas que fallan y requieren ajuste antes de continuar.
- **BLOQUEADO:** Una dependencia técnica insalvable, una contradicción normativa o una restricción del entorno impide continuar de forma segura sin nueva dirección del usuario.

Tras emitir el dictamen, el agente debe **detenerse** y esperar la revisión y nueva autorización del usuario.
