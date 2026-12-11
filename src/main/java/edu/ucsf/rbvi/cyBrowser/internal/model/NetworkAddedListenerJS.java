package edu.ucsf.rbvi.cyBrowser.internal.model;



import org.cytoscape.application.CyUserLog;
import org.cytoscape.model.CyNetwork;
import org.cytoscape.model.events.NetworkAddedEvent;
import org.cytoscape.model.events.NetworkAddedListener;
import org.cytoscape.service.util.CyServiceRegistrar;

import org.apache.log4j.Logger;


public class NetworkAddedListenerJS extends JSListener implements NetworkAddedListener {

	NetworkAddedListenerJS(Bridge bridge, String callback) {
		super(bridge, callback);
	}

	@Override
	public void handleEvent(NetworkAddedEvent e) {
		CyNetwork network = e.getNetwork();
		doCallback(callback, "{\"suid\":"+network.getSUID()+"}");
	}
}
