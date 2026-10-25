package com.lateapex.collie.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Executes one original transaction once; presentation stop/configuration never changes its actor. */
internal class ProxyCallbackViewModel private constructor(id: String) : ViewModel() {
    private val owned = ProxyCallbackHandoff.consumeOwned(id)
    private val session = owned?.session
    private val result = MutableStateFlow<Int>(com.lateapex.collie.R.string.proxy_identity_waiting)
    val status = result.asStateFlow()

    init {
        if (owned == null || session == null) result.value = com.lateapex.collie.R.string.proxy_identity_refused
        else viewModelScope.launch(Dispatchers.IO) {
            val completed = runCatching {
                session.current() && session.coordinator.consumeCallback(owned.callback, session.actor, session::current)
            }.getOrDefault(false)
            if (completed) session.repository.proxyIdentityChanged()
            result.value = if (completed) com.lateapex.collie.R.string.proxy_identity_complete
                else com.lateapex.collie.R.string.proxy_identity_refused
        }
    }
    override fun onCleared() { session?.close() }

    companion object {
        fun retain(activity: AppCompatActivity, id: String): ProxyCallbackViewModel =
            ViewModelProvider(activity, object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    checkNotNull(modelClass.cast(ProxyCallbackViewModel(id)))
            })[ProxyCallbackViewModel::class.java]
    }
}
