package edu.ucsf.rbvi.cyBrowser.internal.model;



import org.cytoscape.application.CyUserLog;
import org.cytoscape.session.events.SessionLoadedEvent;
import org.cytoscape.session.events.SessionLoadedListener;

import org.apache.log4j.Logger;


public class SessionLoadedListenerJS extends JSListener implements SessionLoadedListener {

	SessionLoadedListenerJS(Bridge bridge, String callback) {
		super(bridge, callback);
	}

	@Override
	public void handleEvent(SessionLoadedEvent e) {
		doCallback(callback, null);
	}
}
