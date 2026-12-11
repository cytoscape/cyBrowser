package edu.ucsf.rbvi.cyBrowser.internal.model;



import org.cytoscape.application.CyUserLog;
import org.cytoscape.application.events.SetCurrentNetworkEvent;
import org.cytoscape.application.events.SetCurrentNetworkListener;
import org.cytoscape.model.CyNetwork;
import org.cytoscape.service.util.CyServiceRegistrar;

import org.apache.log4j.Logger;


public class CurrentNetworkListenerJS extends JSListener implements SetCurrentNetworkListener {

	CurrentNetworkListenerJS(Bridge bridge, String callback) {
		super(bridge, callback);
	}

	@Override
	public void handleEvent(SetCurrentNetworkEvent e) {
		CyNetwork network = e.getNetwork();
		doCallback(callback, "{\"suid\":"+network.getSUID()+"}");
	}
}
