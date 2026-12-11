package ar.edu.dai.robotmonitor.data

import ar.edu.dai.robotmonitor.local.OperationEntity
import ar.edu.dai.robotmonitor.local.RobotDao
import ar.edu.dai.robotmonitor.local.RobotEntity
import ar.edu.dai.robotmonitor.mock.OperatorSource
import ar.edu.dai.robotmonitor.remote.ApiClient
import ar.edu.dai.robotmonitor.remote.OperatorDto
import ar.edu.dai.robotmonitor.remote.RobotDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import retrofit2.HttpException
import java.io.IOException
import java.net.SocketTimeoutException

data class OperatorLookup(val source: OperatorSource, val operator: OperatorDto)

// Estado de la última solicitud de cada robot.
sealed interface OperationState {
    data object EnCurso : OperationState
    data class Aceptada(val detail: String) : OperationState      // aceptada no quiere decir ejecutada
    data class Rechazada(val detail: String) : OperationState     // rechazo explícito del gateway
    data class Desconocida(val reason: String) : OperationState   // falló la comunicación, no sabemos qué pasó
}

sealed interface RefreshResult {
    data object Ok : RefreshResult
    data class Error(val reason: String) : RefreshResult
}

// El ViewModel solo habla con el repositorio; Retrofit y Room quedan encapsulados acá.
class RobotRepository(private val client: ApiClient, private val dao: RobotDao) {

    // La UI siempre lee la flota de Room, nunca directo de la respuesta HTTP.
    val robots: Flow<List<RobotDto>> = dao.observarTodos().map { list -> list.map { it.toDto() } }

    // Si es null nunca hubo una consulta exitosa (ni siquiera con flota vacía).
    val lastSync: Flow<Long?> = dao.observarUltimaSync()

    // Si falla no toco Room, así no se pierde la última flota válida.
    suspend fun actualizar(): RefreshResult = try {
        val remote = client.api.obtenerRobots()
        dao.reemplazarTodos(remote.map { it.toEntity() }, System.currentTimeMillis())
        RefreshResult.Ok
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        RefreshResult.Error("Error HTTP ${e.code()}")
    } catch (e: SocketTimeoutException) {
        RefreshResult.Error("Tiempo de espera agotado")
    } catch (e: IOException) {
        RefreshResult.Error("Error de comunicación: ${e.message}")
    } catch (e: Exception) {
        // Acá caen errores que no son de red (por ejemplo de Room).
        RefreshResult.Error("Error inesperado: ${e.message}")
    }

    val operaciones: Flow<Map<String, OperationState>> =
        dao.observarOperaciones().map { list -> list.associate { it.robotId to it.toState() } }

    suspend fun marcarInterrumpidas() = dao.marcarInterrumpidas()

    // Guardo EN_CURSO antes de mandar el POST, así si la app muere en el medio queda registrada.
    suspend fun solicitarOperacion(id: String): OperationState {
        dao.guardarOperacion(OperationEntity(id, "EN_CURSO", ""))
        val result = try {
            val reply = client.api.solicitarOperacion(id)
            if (reply.accepted) OperationState.Aceptada(reply.detail) else OperationState.Rechazada(reply.detail)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            // Un 4xx es una respuesta explícita de que no se procesó. 408 y 5xx no aseguran nada.
            if (e.code() in 400..499 && e.code() != 408) OperationState.Rechazada("HTTP ${e.code()}")
            else OperationState.Desconocida("HTTP ${e.code()}")
        } catch (e: SocketTimeoutException) {
            OperationState.Desconocida("Tiempo de espera agotado")
        } catch (e: Exception) {
            OperationState.Desconocida("Falla de comunicación: ${e.message}")
        }
        dao.guardarOperacion(result.toEntity(id))
        return result
    }

    // No hago fallback al mock si falla el público: el origen tiene que quedar claro.
    suspend fun consultarOperador(): OperatorLookup {
        val source = client.operatorSource()
        val api = if (source == OperatorSource.PUBLIC) client.publicOperator else client.mockOperator
        return OperatorLookup(source, api.consultarOperador())
    }
}

private fun RobotDto.toEntity() = RobotEntity(id, name, sector, battery, status, updatedAt)
private fun RobotEntity.toDto() = RobotDto(id, name, sector, battery, status, updatedAt)

private fun OperationEntity.toState(): OperationState = when (state) {
    "EN_CURSO" -> OperationState.EnCurso
    "ACEPTADA" -> OperationState.Aceptada(detail)
    "RECHAZADA" -> OperationState.Rechazada(detail)
    else -> OperationState.Desconocida(detail)
}

private fun OperationState.toEntity(id: String): OperationEntity = when (this) {
    OperationState.EnCurso -> OperationEntity(id, "EN_CURSO", "")
    is OperationState.Aceptada -> OperationEntity(id, "ACEPTADA", detail)
    is OperationState.Rechazada -> OperationEntity(id, "RECHAZADA", detail)
    is OperationState.Desconocida -> OperationEntity(id, "DESCONOCIDA", reason)
}
