package ar.edu.dai.robotmonitor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ar.edu.dai.robotmonitor.data.OperationState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    // Factory porque el ViewModel recibe el repositorio y el SavedStateHandle por constructor.
    private val viewModel: RobotViewModel by viewModels {
        viewModelFactory { initializer { RobotViewModel((application as RobotApp).repository, createSavedStateHandle()) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF174C72))) {
                // WithLifecycle para que no siga recolectando en segundo plano.
                val state by viewModel.state.collectAsStateWithLifecycle()
                RobotScreen(
                    state = state,
                    onSearchChange = viewModel::onSearchChange,
                    onFilterChange = viewModel::onFilterChange,
                    onRefresh = viewModel::actualizar,
                    onOperator = viewModel::consultarOperador,
                    onOperation = viewModel::solicitar
                )
            }
        }
    }
}

// La pantalla no tiene estado propio: recibe el estado y avisa las acciones.
@Composable
fun RobotScreen(
    state: RobotUiState,
    onSearchChange: (String) -> Unit,
    onFilterChange: (RobotFilter) -> Unit,
    onRefresh: () -> Unit,
    onOperator: () -> Unit,
    onOperation: (String) -> Unit
) {
    Scaffold { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text("Robot Operations Monitor", style = MaterialTheme.typography.headlineSmall)
                Text("DAI · Proyecto base", style = MaterialTheme.typography.labelMedium)
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Operador", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = onOperator,
                            enabled = !state.operatorLoading) { Text("Consultar operador") }
                        if (state.operatorLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.operatorMessage, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                OutlinedTextField(value = state.search, onValueChange = onSearchChange,
                    label = { Text("Buscar por nombre o ID") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
            }
            item {
                Button(onClick = onRefresh, enabled = !state.loading,
                    modifier = Modifier.fillMaxWidth()) { Text("Actualizar") }
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                FleetStatusText(state)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = state.filter == RobotFilter.TODOS,
                        onClick = { onFilterChange(RobotFilter.TODOS) }, label = { Text("Todos") })
                    FilterChip(selected = state.filter == RobotFilter.CRITICOS,
                        onClick = { onFilterChange(RobotFilter.CRITICOS) },
                        label = { Text("Críticos (ERROR o batería < 20%)") })
                }
            }
            item { Text("Robots: ${state.robots.size}", style = MaterialTheme.typography.titleMedium) }
            items(state.robots, key = { it.robot.id }) { item ->
                RobotCard(item, onOperation = { onOperation(item.robot.id) })
            }
        }
    }
}

@Composable
private fun FleetStatusText(state: RobotUiState) {
    val hora = state.lastSync?.let {
        DateTimeFormatter.ofPattern("HH:mm:ss").format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))
    }
    val (text, isError) = when (state.fleetStatus) {
        FleetStatus.CARGA_INICIAL -> "Cargando flota..." to false
        FleetStatus.CON_DATOS -> "Flota actualizada a las $hora" to false
        FleetStatus.VACIA_CONFIRMADA -> "Flota vacía confirmada (consulta de las $hora)" to false
        FleetStatus.ERROR_SIN_DATOS -> "${state.error}. No hay datos almacenados." to true
        FleetStatus.ERROR_CON_DATOS -> "${state.error}. Se muestran los datos guardados de las $hora." to true
    }
    Text(text, style = MaterialTheme.typography.bodyMedium,
        color = if (isError) MaterialTheme.colorScheme.error else Color.Unspecified)
}

@Composable
private fun RobotCard(item: RobotItem, onOperation: () -> Unit) {
    val robot = item.robot
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("${robot.id} · ${robot.name}", style = MaterialTheme.typography.titleMedium)
            Text("Sector: ${robot.sector}")
            Text("Batería: ${robot.battery}% · Estado: ${robot.status}")
            LinearProgressIndicator(progress = (robot.battery / 100f).coerceIn(0f, 1f),
                modifier = Modifier.fillMaxWidth())
            Text("Telemetría de hace ${item.ageSeconds} s", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onOperation, enabled = item.blockReason == null,
                modifier = Modifier.fillMaxWidth()) {
                Text("Solicitar operación")
            }
            item.blockReason?.let {
                Text("No se puede solicitar: $it", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            OperationText(item.operation)
        }
    }
}

@Composable
private fun OperationText(op: OperationState?) {
    when (op) {
        null -> Unit
        OperationState.EnCurso -> {
            Text("Solicitud en curso...", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        is OperationState.Aceptada -> Text(
            "Aceptada: ${op.detail}. La aceptación no confirma la ejecución física.",
            style = MaterialTheme.typography.bodySmall, color = Color(0xFF1B5E20))
        is OperationState.Rechazada -> Text(
            "Rechazada explícitamente: ${op.detail}.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        is OperationState.Desconocida -> Text(
            "Resultado desconocido (${op.reason}). No se reenvió: verificar el estado del robot antes de reintentar.",
            style = MaterialTheme.typography.bodySmall, color = Color(0xFFE65100))
    }
}
