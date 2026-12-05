//go:build android

package libbox

import (
	"errors"

	iptproxy "github.com/tladesignz/IPtProxy.git"
)

type TorTransportEvents interface {
	Connected(name string)
	Error(name string, message string)
	Stopped(name string, message string)
}

type TorPluggableTransportController struct {
	controller *iptproxy.Controller
}

type torTransportEventsAdapter struct {
	listener TorTransportEvents
}

func (adapter torTransportEventsAdapter) Connected(name string) {
	adapter.listener.Connected(name)
}

func (adapter torTransportEventsAdapter) Error(name string, err error) {
	message := ""
	if err != nil {
		message = err.Error()
	}
	adapter.listener.Error(name, message)
}

func (adapter torTransportEventsAdapter) Stopped(name string, err error) {
	message := ""
	if err != nil {
		message = err.Error()
	}
	adapter.listener.Stopped(name, message)
}

func NewTorPluggableTransportController(
	stateDir string,
	enableLogging bool,
	unsafeLogging bool,
	logLevel string,
	events TorTransportEvents,
) (*TorPluggableTransportController, error) {
	var transportEvents iptproxy.OnTransportEvents
	if events != nil {
		transportEvents = torTransportEventsAdapter{listener: events}
	}
	controller := iptproxy.NewController(stateDir, enableLogging, unsafeLogging, logLevel, transportEvents)
	if controller == nil {
		return nil, errors.New("IPtProxy controller initialization failed")
	}
	return &TorPluggableTransportController{controller: controller}, nil
}

func (controller *TorPluggableTransportController) Start(name string) error {
	if controller == nil || controller.controller == nil {
		return errors.New("IPtProxy controller is not initialized")
	}
	return controller.controller.Start(name, "")
}

func (controller *TorPluggableTransportController) LocalAddress(name string) string {
	if controller == nil || controller.controller == nil {
		return ""
	}
	return controller.controller.LocalAddress(name)
}

func (controller *TorPluggableTransportController) Stop(name string) {
	if controller != nil && controller.controller != nil {
		controller.controller.Stop(name)
	}
}
