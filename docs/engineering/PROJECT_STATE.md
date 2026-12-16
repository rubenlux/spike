# SPIKER — ESTADO ACTUAL DEL PROYECTO Y MEMORIA DE TRABAJO

**Ubicación:** `docs/engineering/PROJECT_STATE.md`  
**Última actualización:** 2026-10-24  
**Propósito:** Servir como memoria técnica persistente del estado real de la arquitectura, especificaciones, defectos abiertos y tareas en curso.

---

## 1. ESPECIFICACIONES NORMATIVAS Y ESTADO DE CONFORMIDAD

| Especificación | Título / Ámbito | Estado en Código | Nivel de Verificación Real |
| :--- | :--- | :--- | :--- |
| **SPEC-001** | Architecture Overview | Vigente | Arquitectura modular |
| **SPEC-002** | Common Core Taxonomy & Types | Implementado | Pruebas de dominio en verde |
| **SPEC-003** | Node Identity & Canonical Enc. | Implementado (`IdentityDocumentCodec`) | Unitario y serialización |
| **SPEC-004** | Offline Discovery & Identity Ex. | Implementado (Intercambio BLE Fase A) | Integración simulada (en memoria) |
| **SPEC-005** | Mutual Auth & Secure Session | Implementado (`SecureSessionCoreImpl`) | Unitario e integración criptográfica |
| **SPEC-006** | Hybrid Transport Orchestrator | Implementado (Binding + Activation + Data) | Integración local loopback / simulación |
| **SPEC-007** | Reliable Stream Engine | Implementado | Unitario |
| **SPEC-008** | Transfer Core & Segmentation | Implementado | Unitario |
| **SPEC-009** | Peer Trust & Policy Engine | Implementado (`PolicyEvaluationEngine`) | Unitario y reglas DEFAULT DENY |
| **SPEC-010** | Local Peer Directory & SAS | Implementado (`VerificationSessionService`) | Integración simulada + durable Android |
| **SPEC-011** | Encounter Journal & Analytics | Implementado | Unitario |
| **SPEC-012** | DTN Store-and-Forward Routing | Implementado en módulos core | Unitario |

> [!WARNING]
> **VALIDACIÓN FÍSICA PENDIENTE:**  
> Ninguna de las especificaciones de transporte (SPEC-004, SPEC-006, SPEC-010) ha sido validada entre dos teléfonos Android físicos reales. Toda prueba reportada hasta la fecha ha sido ejecutada en entornos JVM/Robolectric con canales simulados en memoria o sockets TCP locales.

---

## 2. INVARIANTES FUNDAMENTALES DEL SISTEMA

1. **Operación Zero-Internet:** Spiker no requiere ni utiliza conectividad a Internet ni servidores centrales; opera exclusivamente sobre interfaces de radio local (Bluetooth Low Energy y Wi-Fi Direct).
2. **Identidad Válida ≠ Identidad Confiable:** Un documento de identidad (`IdentityDocument`) válido criptográficamente solo califica al par como `OBSERVED`. Para acceder al plano de datos requiere pasar a `TRUSTED` mediante verificación fuera de banda (ceremonia SAS).
3. **DEFAULT DENY:** Todo intento de acceso a datos sin un `CapabilityGrant(ALLOW)` vigente y el estado de confianza requerido por la capacidad es rechazado de inmediato.
4. **Bloqueo en CONTROL_ONLY (DEF-IMP-01):** Ninguna carga útil de aplicación puede ser transmitida por canales de control ni antes de que el enlace híbrido alcance `HYBRID_ACTIVE`.
5. **Separación de Transporte Físico y Autorización Lógica:** Un socket TCP conectado no confiere autorización de aplicación. La vinculación criptográfica, la activación formal y la política de seguridad son independientes del estado físico del enlace.

---

## 3. AUDITORÍA DE SEGURIDAD DEF-CRIT-02: ESTADO DE HALLAZGOS (DEF-SEC-01 a DEF-SEC-07)

Tras la auditoría de seguridad de las Fases A y B de DEF-CRIT-02, se identificaron 7 hallazgos que deben corregirse bajo la regla estricta de **un solo defecto por tarea autorizada**:

| Hallazgo | Severidad | Descripción Resumida | Estado Actual |
| :--- | :--- | :--- | :--- |
| **DEF-SEC-01** | CRÍTICA | `EvidenceId` inconsistente en confirmación SAS (`ev-$sessionId` no existe; sesión ya completada lanza excepción silenciada). | **CORREGIDO EN WORKING TREE (Pendiente commit)** |
| **DEF-SEC-02** | ALTA | Clave pública del par confiable no se fijaba (`recordTrustedKey` nunca invocado en producción). | **CORREGIDO EN WORKING TREE (Pendiente commit)** |
| **DEF-SEC-03** | ALTA | Defecto de multiplexación del plano de control BLE, validación contextual de SecureRecordType, avance seguro de secuencia y desacoplamiento de cierre en BleControlPlaneMultiplexer. | **CORREGIDO EN WORKING TREE (Pendiente commit)** |
| **DEF-SEC-04** | MEDIA | Ausencia de validación de `sessionId` y `verificationSessionId` en tramas `SAS_CONFIRM`/`REJECT`. | **PENDIENTE DE AUTORIZACIÓN** |
| **DEF-SEC-05** | MEDIA | Limpieza incompleta de estado en `rejectSas` (no resetea flags ni cancela listener coroutine). | **PENDIENTE DE AUTORIZACIÓN** |
| **DEF-SEC-06** | BAJA | Fallback destructivo en reemplazo atómico de archivos (`delete` antes de `rename` en storage durable). | **PENDIENTE DE AUTORIZACIÓN** |
| **DEF-SEC-07** | BAJA | Brecha de pruebas: las pruebas previas llamaban a servicios de dominio aislados, enmascarando fallos del coordinador. | **PARCIALMENTE CUBIERTO (test11 y test12 agregados)** |

---

## 4. ESTADO DE LA TAREA DEF-SEC-02

- **Alcance Autorizado:** Exclusivamente la fijación durable de la clave pública del par al completar la ceremonia de confianza, y el rechazo ante sustitución de clave.
- **Implementación Realizada en Árbol Local:**
  - `AndroidDurablePeerIdentityRepository.kt`: Agregada sobrecarga `recordTrustedKey(nodeId: NodeId, publicKeyBytes: ByteArray)`.
  - `SpikerHostCoordinator.kt`: En `checkAndCompleteSasTrust`, se obtiene la clave auténtica desde `activeHostIdentity?.getRemoteIdentity(remoteNodeId)?.publicKey?.bytes` y se invoca `recordTrustedKey`. En caso de fallo o clave inconsistente, la función aborta con fallo seguro sin otorgar grants.
  - `SpikerPeerTrustAndSasIntegrationTest.kt`: Incorporado `test11` verificando fijación durable, persistencia en disco tras recrear repositorio y rechazo de clave sustituta con `IllegalStateException`.
- **Verificación Ejecutada:**
  - `test11` ejecutado: `BUILD SUCCESSFUL` (0 errores).
  - Suite completa `:apps:android-spiker:testDebugUnitTest`: `BUILD SUCCESSFUL` (27 tareas ejecutadas, 0 errores).
  - Regresiones `:core:peer-directory-testing:test` y `:core:security-testing:test`: `BUILD SUCCESSFUL` (0 errores).
- **Pendiente:** Ningún archivo ha sido staged ni commiteado.

---

## 5. ESTADO DE LA TAREA DEF-SEC-03

- **Alcance Autorizado:** Resolución integral del defecto de multiplexación del plano de control BLE:
  1. Validación criptográfica contextual de `SecureRecordType` en `SecureSessionCore.decrypt` antes de descifrado AEAD.
  2. Invariante estricto de secuencia: `expectedReceiveSequence` no avanza ante discrepancias de tipo ni fallos de autenticación AEAD.
  3. Desacoplamiento de estado terminal lógico (`isClosed`/`terminate`) y cierre físico de canal en `BleControlPlaneMultiplexer`.
  4. Incorporación del tipo normativo `IDENTITY_VERIFICATION` (ordinal 7) en dominio, contratos y wire format para ceremonias SAS.
  5. Protección en `rejectSas()`: no transmitir ni cifrar antes de estado `BOUND` (evita consumo prematuro de secuencia), aplicando localmente la política DEFAULT DENY.
- **Implementación Realizada en Árbol Local:**
  - `core/secure-session-domain`: Añadido `IDENTITY_VERIFICATION` (ordinal 7) a `SecureRecordType` y `RecordTypeMismatch` a `SecureSessionError`.
  - `core/secure-session-contracts`: Firma de `decrypt()` enriquecida con `expectedRecordType: SecureRecordType = SecureRecordType.CONTROL`.
  - `core/secure-session-application`: `SecureSessionCoreImpl.decrypt()` valida `record.recordType == expectedRecordType` antes de construir AAD / descifrar AEAD; emite evento `SECURE_RECORD_REJECTED` y lanza `RecordTypeMismatch` sin avanzar secuencia.
  - `core/hybrid-transport-application`: `TransportActivationService` actualizado a `SecureRecordType.TRANSPORT_UPGRADE`.
  - `apps/android-spiker`:
    - `BleControlPlaneMultiplexer`: Transición atómica de `isClosed`, terminación limpia de `readerLoop` notificando a receptores y fallando envíos con `IOException`, y separación entre cierre lógico y `channel.close()`.
    - `SpikerHostCoordinator`: Uso de `IDENTITY_VERIFICATION` en SAS, verificación de estado `BOUND` antes de transmisión en `rejectSas()`, y aplicación invariable de DEFAULT DENY.
- **Especificaciones y Documentación:**
  - `specs/005-secure-session/spec.md`: Actualizadas secciones 42 (validación contextual y secuencia), 43 (`IDENTITY_VERIFICATION = 7`) y 61 (taxonomía con `RecordTypeMismatch`).
  - `docs/protocol/SECURE-SESSION-WIRE-FORMAT.md`: Registrado `IDENTITY_VERIFICATION = 7` y el invariante de validación contextual.
- **Verificación Ejecutada:**
  - `BleControlPlaneMultiplexerTest` (tests 1 a 13 completos, incluyendo reproducción de defecto, terminación de lector, notificación de receptores y separación de cierres): `BUILD SUCCESSFUL`.
  - `SecureSessionRecordTypeTest` (5 escenarios normativos: mismatch sin consumo de secuencia, tamper de wire format detectado por AEAD, ordinal 7, recuperación inmediata tras mismatch con mensaje legítimo): `BUILD SUCCESSFUL`.
  - `TransportActivationServiceTest` (emisión de activación con `TRANSPORT_UPGRADE`, rechazo de otros tipos): `BUILD SUCCESSFUL`.
  - `SpikerPeerTrustAndSasIntegrationTest` (incluyendo `test12` para `rejectSas` antes de `BOUND` y DEFAULT DENY): `BUILD SUCCESSFUL`.
- **Pendiente de Validación Física:**
  - El transporte físico entre dos dispositivos Android reales sigue pendiente de prueba de campo. Las pruebas se ejecutaron en la JVM con canales BLE y sockets TCP simulados.

---

## 6. ESTADO DE LA TAREA DEF-SEC-01

- **Alcance Autorizado:** Resolución integral de la inconsistencia de `EvidenceId` en confirmación SAS y fallos de concurrencia:
  1. Retención en memoria de la evidencia verificada real (`activeEvidenceId = evidence.verificationEvidenceId`) en `confirmSas()`.
  2. Eliminación de la búsqueda ficticia `VerificationEvidenceId("ev-$sessionId")` y del fallback erróneo `?: vSessionService.confirmSasMatch(vSessionId)` en `listenForSasControl()`.
  3. Control de concurrencia e idempotencia mediante `sasCompletionMutex` y flags atómicos (`isConfirmingSas`, `sasTrustCompleted`), garantizando que la finalización de confianza se ejecute exactamente una vez sin colisiones de `PeerAlreadyActivelyBound`.
  4. Resiliencia y recuperación ante fallos parciales: si una operación intermedia falla, no se marca la confianza como completada, permitiendo reintentar y reutilizar vínculos verificados existentes.
  5. Desactivación inmediata de `canConfirmSas` en la UI para prevenir pulsaciones dobles o replays locales.
  6. Eliminación del silenciamiento ciego de excepciones en el listener (`catch (_: Exception) {}`), proveyendo logging diagnóstico útil sin exponer material criptográfico.
- **Implementación Realizada en Árbol Local:**
  - `apps/android-spiker/src/main/kotlin/spike/android/SpikerHostCoordinator.kt`:
    - Incorporados `activeEvidenceId`, `isConfirmingSas`, `sasTrustCompleted` y `sasCompletionMutex`.
    - `confirmSas()`: Validación de no reentrancia, desactivación inmediata de `canConfirmSas` en UI, retención de `activeEvidenceId` y reseteo de flag en fallo.
    - `listenForSasControl()`: Uso de `activeEvidenceId`, eliminación de búsqueda `"ev-$sessionId"` y reconfirmación ilegal, manejo explícito de errores y diagnóstico en catch.
    - `checkAndCompleteSasTrust()`: Exclusión mutua con `sasCompletionMutex`, idempotencia en vinculación (`findActiveBindingByPeer`), preservación de invariantes DEFAULT DENY y orden estricto de finalización.
    - `teardown()` e `initiateSasVerification()`: Limpieza completa de variables de estado SAS.
  - `apps/android-spiker/src/test/kotlin/spike/android/SpikerPeerTrustAndSasIntegrationTest.kt`:
    - `test13_DefSec01_SasMutualConfirmation_LocalFirstThenRemoteCompletesTrust`: Simula confirmación local primero, verifica ausencia de `"ev-$sessionId"`, rechazo a reconfirmar y finalización exitosa tras recepción remota.
    - `test14_DefSec01_SasMutualConfirmation_RemoteFirstThenLocalCompletesTrust`: Simula recepción de confirmación remota primero y confirmación local posterior.
    - `test15_DefSec01_SasConcurrentConfirmation_BothCompleteCleanlyAndIdempotently`: Simula finalización concurrente simultánea protegida por mutex sin colisiones ni duplicación.
    - `test16_DefSec01_DoubleClickLocalConfirm_IsIdempotent`: Simula doble pulsación local inmediata garantizando ejecución única de `confirmSasMatch`.
- **Verificación Ejecutada:**
  - `:apps:android-spiker:testDebugUnitTest`: `BUILD SUCCESSFUL` (28 tareas ejecutadas, 0 errores, incluyendo tests 13 al 16).
  - Regresiones de suites core `:core:peer-directory-testing:test`, `:core:security-testing:test`, `:core:secure-session-testing:test`: `BUILD SUCCESSFUL` (18 tareas ejecutadas, 0 errores).
  - Test de regresión de multiplexación `:apps:android-spiker:testDebugUnitTest --tests "spike.android.BleControlPlaneMultiplexerTest"`: `BUILD SUCCESSFUL` (0 errores).
- **Pendiente:** Ningún archivo ha sido staged ni commiteado.

