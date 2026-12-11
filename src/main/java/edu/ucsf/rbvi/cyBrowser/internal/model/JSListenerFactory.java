package edu.ucsf.rbvi.cyBrowser.internal.model;

import java.util.Properties;



import org.cytoscape.application.CyUserLog;
import org.cytoscape.application.events.SetCurrentNetworkListener;
import org.cytoscape.application.events.SetCurrentNetworkViewListener;
import org.cytoscape.command.StringToModel;
import org.cytoscape.model.CyEdge;
import org.cytoscape.model.CyIdentifiable;
import org.cytoscape.model.CyNetwork;
import org.cytoscape.model.CyNode;
import org.cytoscape.model.CyTable;
import org.cytoscape.model.events.AboutToRemoveEdgesListener;
import org.cytoscape.model.events.AboutToRemoveNodesListener;
import org.cytoscape.model.events.NetworkAddedListener;
import org.cytoscape.model.events.RowsSetEvent;
import org.cytoscape.model.events.RowsSetListener;
import org.cytoscape.service.util.CyServiceRegistrar;
import org.cytoscape.session.events.SessionLoadedListener;

import org.apache.log4j.Logger;


public class JSListenerFactory {
	public static JSListener createListener(CyServiceRegistrar registrar, Bridge bridge, 
	                                        String type, String callback) {
		JSListener.ListenerType listenerType = JSListener.ListenerType.getType(type);
		if (listenerType == null) return null;
		switch(listenerType) {
		case NETWORKLOADED:
			{
				NetworkAddedListenerJS listener = new NetworkAddedListenerJS(bridge, callback);
				registrar.registerService(listener, NetworkAddedListener.class, new Properties());
				return listener;
			}
		case SESSIONLOADED:
			{
				SessionLoadedListenerJS listener = new SessionLoadedListenerJS(bridge, callback);
				registrar.registerService(listener, SessionLoadedListener.class, new Properties());
				return listener;
			}
		case NODESELECTION:
		case EDGESELECTION:
			return createListener(registrar, bridge, type, null, callback);
		case CURRENTNETWORK:
			{
				CurrentNetworkListenerJS listener = new CurrentNetworkListenerJS(bridge, callback);
				registrar.registerService(listener, SetCurrentNetworkListener.class, new Properties());
				return listener;
			}
		case CURRENTVIEW:
			{
				CurrentNetworkViewListenerJS listener = new CurrentNetworkViewListenerJS(bridge, callback);
				registrar.registerService(listener, SetCurrentNetworkViewListener.class, new Properties());
				return listener;
			}
		default:
			return null;
		}
	}

	public static JSListener createListener(CyServiceRegistrar registrar, Bridge bridge, String type, 
	                                        CyNetwork network, String callback) {
		JSListener.ListenerType listenerType = JSListener.ListenerType.getType(type);
		if (listenerType == null) return null;

		Class listenerClass;
		JSListener listener;
		switch(listenerType) {
		case NODESELECTION:
			listenerClass = RowsSetListener.class;
			listener = new NetworkObjectListenerJS(bridge, network, callback, CyNode.class);
			break;
		case EDGESELECTION:
			listenerClass = RowsSetListener.class;
			listener = new NetworkObjectListenerJS(bridge, network, callback, CyEdge.class);
			break;
		case EDGEDELETION:
			listenerClass = AboutToRemoveEdgesListener.class;
			listener = new NetworkObjectListenerJS(bridge, network, callback, CyEdge.class);
			break;
		case NODEDELETION:
			listenerClass = AboutToRemoveNodesListener.class;
			listener = new NetworkObjectListenerJS(bridge, network, callback, CyNode.class);
			break;
		default:
			return null;
		}
		registrar.registerService(listener, listenerClass, new Properties());
		return listener;
	}
}
