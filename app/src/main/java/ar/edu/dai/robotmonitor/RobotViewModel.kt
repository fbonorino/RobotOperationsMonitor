package ar.edu.dai.robotmonitor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ar.edu.dai.robotmonitor.data.OperationState
import ar.edu.dai.robotmonitor.data.RefreshResult
import ar.edu.dai.robotmonitor.data.RobotRepository
import ar.edu.dai.robotmonitor.mock.OperatorSource
import ar.edu.dai.robotmonitor.remote.RobotDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Estados posibles de la flota que se le muestran al operador.
enum class FleetStatus { CARGA_INICIAL, CON_DATOS, VACIA_CONFIRMADA, ERROR_SIN_DATOS, ERROR_CON_DATOS }

// El filtro vive en el ViewModel para que no se pierda al rotar.
enum class RobotFilter { TODOS, CRITICOS }

// Crítico = ERROR o batería menor a 20. Con 20 justo no cuenta como crítico.
fun RobotDto.isCritical() = status == "ERROR" || battery < 20

const val MAX_TELEMETRY_AGE_MS = 30_000L
const val MIN_BATTERY = 20

// Las 4 condiciones para poder solicitar. Devuelve null si se puede o el motivo si no.
// La uso tanto para el botón como dentro de solicitar(), así no quedan dos reglas distintas.
fun motivoBloqueo(robot: RobotDto, now: Long, enCurso: Boolean): String? {
    val age = now - robot.updatedAt
    return when {
        enCurso -> "Ya hay una solicitud en curso para este robot"
        robot.status != "IDLE" -> "Estado ${robot.status}: se requiere IDLE"
        robot.battery < MIN_BATTERY -> "Batería ${robot.battery}%: se requiere al menos $MIN_BATTERY%"
        age > MAX_TELEMETRY_AGE_MS -> "Telemetría de ${age / 1000} s: máximo ${MAX_TELEMETRY_AGE_MS / 1000} s"
        else -> null
    }
}

data class RobotItem(
    val robot: RobotDto,
    val ageSeconds: Long,
    val blockReason: String?,          // null si se puede solicitar
    val operation: OperationState?     // último resultado de este robot
)

data class RobotUiState(
    val robots: List<RobotItem> = emptyList(), // ya filtrados
    val fleetStatus: FleetStatus = FleetStatus.CARGA_INICIAL,
    val lastSync: Long? = null,               // última consulta exitosa (sale de Room)
    val error: String? = null,                // error de la última consulta
    val search: String = "",
    val filter: RobotFilter = RobotFilter.TODOS,
    val loading: Boolean = false,
    val enCurso: Set<String> = emptySet(),    // ids con solicitud en curso (guard en memoria)
    val operatorLoading: Boolean = false,
    val operatorMessage: String = "Sin consulta"
)

class RobotViewModel(
    private val repository: RobotRepository,
    private val savedState: SavedStateHandle
) : ViewModel() {

    // No lo pedía la consigna (solo rotación), pero guardo el filtro en SavedStateHandle
    // para que también se mantenga si Android mata el proceso en segundo plano.
    private val ui = MutableStateFlow(
        RobotUiState(filter = RobotFilter.valueOf(savedState["filter"] ?: RobotFilter.TODOS.name))
    )

    // Flota completa sin filtrar, la necesito en solicitar() para validar.
    // Arranca en null para no mostrar "flota vacía" antes de que Room lea la base.
    private val fleet: StateFlow<List<RobotDto>?> =
        repository.robots.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Tick cada 1 s para que la antigüedad y el límite de 30 s se actualicen sin volver a consultar.
    // Con WhileSubscribed deja de correr cuando la app pasa a segundo plano.
    private val clock = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000)
        }
    }

    // Combino Room + estado de pantalla + reloj. Se recalcula cuando cambia cualquiera.
    val state: StateFlow<RobotUiState> =
        combine(fleet.filterNotNull(), repository.lastSync, ui, clock, repository.operaciones) { robots, lastSync, s, now, ops ->
            // Hay datos si hubo una sync exitosa o si Room ya tiene robots (ej. base migrada sin sync_meta).
            val hayDatos = lastSync != null || robots.isNotEmpty()
            val status = when {
                !hayDatos && s.error != null -> FleetStatus.ERROR_SIN_DATOS
                !hayDatos -> FleetStatus.CARGA_INICIAL
                s.error != null -> FleetStatus.ERROR_CON_DATOS
                robots.isEmpty() -> FleetStatus.VACIA_CONFIRMADA
                else -> FleetStatus.CON_DATOS
            }
            val items = robots.filter {
                (it.name.contains(s.search, ignoreCase = true) || it.id.contains(s.search, ignoreCase = true)) &&
                    (s.filter == RobotFilter.TODOS || it.isCritical())
            }.map {
                // El EnCurso en memoria tiene prioridad; el resto del resultado viene de Room.
                val op = if (it.id in s.enCurso) OperationState.EnCurso else ops[it.id]
                RobotItem(
                    robot = it,
                    ageSeconds = ((now - it.updatedAt) / 1000).coerceAtLeast(0),
                    blockReason = motivoBloqueo(it, now, op == OperationState.EnCurso),
                    operation = op
                )
            }
            s.copy(robots = items, fleetStatus = status, lastSync = lastSync)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RobotUiState())

    // Carga inicial en init y no en un LaunchedEffect, así rotar no vuelve a consultar.
    init {
        // Si quedó alguna solicitud EN_CURSO de una ejecución anterior, la paso a DESCONOCIDA.
        viewModelScope.launch { repository.marcarInterrumpidas() }
        actualizar()
    }

    fun onSearchChange(text: String) = ui.update { it.copy(search = text) }

    fun onFilterChange(filter: RobotFilter) {
        savedState["filter"] = filter.name
        ui.update { it.copy(filter = filter) }
    }

    fun actualizar() {
        // Chequeo antes de lanzar la corrutina para que un doble toque no haga dos GET.
        if (ui.value.loading) return
        ui.update { it.copy(loading = true) }
        viewModelScope.launch {
            try {
                // Si salió bien los datos llegan solos por el Flow de Room.
                val error = (repository.actualizar() as? RefreshResult.Error)?.reason
                ui.update { it.copy(error = error) }
            } finally {
                ui.update { it.copy(loading = false) }
            }
        }
    }

    fun solicitar(id: String) {
        // Valido de nuevo acá aunque el botón ya esté deshabilitado.
        val robot = fleet.value?.find { it.id == id } ?: return
        if (motivoBloqueo(robot, System.currentTimeMillis(), id in ui.value.enCurso) != null) return
        // Marco EnCurso antes del launch: si llega un segundo toque ya lo ve y no pasa la validación.
        ui.update { it.copy(enCurso = it.enCurso + id) }
        viewModelScope.launch {
            try {
                // El repositorio guarda el resultado en Room y la UI lo recibe por el Flow.
                repository.solicitarOperacion(id)
            } finally {
                // En el finally siempre se libera el EnCurso. No reintento automáticamente.
                ui.update { it.copy(enCurso = it.enCurso - id) }
            }
        }
    }

    fun consultarOperador() {
        if (ui.value.operatorLoading) return
        ui.update { it.copy(operatorLoading = true, operatorMessage = "Consultando operador...") }
        viewModelScope.launch {
            try {
                val lookup = repository.consultarOperador()
                val origen = if (lookup.source == OperatorSource.PUBLIC) "HTTPS público" else "Mock local"
                ui.update { it.copy(operatorMessage = "$origen: ${lookup.operator.name} (${lookup.operator.username})") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update { it.copy(operatorMessage = "No se pudo consultar el operador.") }
            } finally {
                ui.update { it.copy(operatorLoading = false) }
            }
        }
    }
}
