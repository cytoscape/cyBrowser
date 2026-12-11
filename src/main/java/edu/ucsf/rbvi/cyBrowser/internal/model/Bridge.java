package edu.ucsf.rbvi.cyBrowser.internal.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.swing.SwingUtilities;

import org.apache.log4j.Logger;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.callback.CefQueryCallback;
import org.cef.handler.CefMessageRouterHandlerAdapter;
import org.cytoscape.application.CyUserLog;
import org.cytoscape.command.CommandExecutorTaskFactory;
import org.cytoscape.command.StringToModel;
import org.cytoscape.model.CyNetwork;
import org.cytoscape.service.util.CyServiceRegistrar;
import org.cytoscape.work.FinishStatus;
import org.cytoscape.work.ObservableTask;
import org.cytoscape.work.SynchronousTaskManager;
import org.cytoscape.work.TaskIterator;
import org.cytoscape.work.TaskObserver;
import org.cytoscape.work.json.JSONResult;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import edu.ucsf.rbvi.cyBrowser.internal.view.SwingBrowser;

/**
 * The window.cybrowser object seen by web pages.
 *
 * Pages call into Java through Chromium's message router (window.cefQuery):
 * {@link #SHIM} defines window.cybrowser with the same methods the JavaFX
 * version exposed, each of which sends {"method":..., "args":[...]} to
 * {@link #onQuery}.  Callbacks are named global functions (or, new with JCEF,
 * function objects) that Java calls with {@link #callJS}.
 */
public class Bridge extends CefMessageRouterHandlerAdapter {
	// Injected into the main frame each time a page finishes loading
	public static final String SHIM = String.join("\n",
		"(function() {",
		"  if (window.cybrowser && window.cybrowser.__jcef) return;",
		"  var nextCallback = 0;",
		"  function cb(f) {",
		"    if (typeof f !== 'function') return f == null ? null : String(f);",
		"    var name = '__cybrowserCallback' + (nextCallback++);",
		"    window[name] = f;",
		"    return name;",
		"  }",
		"  function call(method, args) {",
		"    window.cefQuery({request: JSON.stringify({method: method, args: args}), persistent: false,",
		"      onSuccess: function() {},",
		"      onFailure: function(code, msg) { console.error('cybrowser.' + method + ': ' + msg); }});",
		"  }",
		"  window.cybrowser = {",
		"    __jcef: true,",
		"    log: function(text) { call('log', [String(text)]); },",
		"    cyLog: function(text) { call('cyLog', [String(text)]); },",
		"    executeCyCommand: function(command) { call('executeCyCommand', [command]); },",
		"    executeCyCommandWithResults: function(command, callback) {",
		"      call('executeCyCommandWithResults', [command, cb(callback)]); },",
		"    downloadFile: function(href, fileName) { call('downloadFile', [href, fileName == null ? null : fileName]); },",
		"    registerSelectionListeners: function(types, network, callback) {",
		"      call('registerSelectionListeners', [String(types), network == null ? null : network, cb(callback)]); },",
		"    registerListeners: function(types, callback) { call('registerListeners', [String(types), cb(callback)]); },",
		"    clearListeners: function() { call('clearListeners', []); }",
		"  };",
		"})();");

	private static final String RESULT_METHOD = "__result";
	private static final long EVAL_TIMEOUT_SECONDS = 30;

	// Shared pool for running commands off the UI thread.  A cached pool
	// reuses idle threads (which exit after 60s) so we don't leak a thread per
	// command, while still letting commands run concurrently.  Daemon threads
	// so they never hold up Cytoscape shutdown.
	private static final AtomicInteger threadCount = new AtomicInteger();
	private static final ExecutorService COMMAND_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "CyBrowser-command-" + threadCount.incrementAndGet());
		t.setDaemon(true);
		return t;
	});

	private static final Gson gson = new Gson();

	private final CefBrowser browser;
	private final CommandExecutorTaskFactory commandTaskFactory;
	private final StringToModel stringToModel;
	private final SynchronousTaskManager taskManager;
	private final CyServiceRegistrar registrar;
	private SwingBrowser parent;
	private final List<JSListener> listeners;

	private final AtomicLong evalCount = new AtomicLong();
	private final Map<Long, CompletableFuture<String>> pendingEvals = new ConcurrentHashMap<>();

	final Logger logger = Logger.getLogger(CyUserLog.NAME);

	public Bridge(final CefBrowser browser, final CyServiceRegistrar registrar, final SwingBrowser parent) {
		this.browser = browser;
		this.parent = parent;

		// Get the services we'll need
		commandTaskFactory = registrar.getService(CommandExecutorTaskFactory.class);
		taskManager = registrar.getService(SynchronousTaskManager.class);
		stringToModel = registrar.getService(StringToModel.class);
		listeners = new ArrayList<JSListener>();
		this.registrar = registrar;
	}

	// The browser can be moved between a window and a CytoPanel
	public void setParent(SwingBrowser parent) { this.parent = parent; }

	/*
	 * JS -> Java
	 */
	@Override
	public boolean onQuery(CefBrowser browser, CefFrame frame, long queryId, String request,
	                       boolean persistent, CefQueryCallback callback) {
		String method;
		JsonArray args;
		try {
			JsonObject obj = JsonParser.parseString(request).getAsJsonObject();
			method = obj.get("method").getAsString();
			args = obj.has("args") ? obj.getAsJsonArray("args") : new JsonArray();
		} catch (Exception e) {
			return false; // Not ours: let another router handler have it
		}

		try {
			switch (method) {
				case "log": log(arg(args, 0)); break;
				case "cyLog": cyLog(arg(args, 0)); break;
				case "executeCyCommand": executeCyCommand(arg(args, 0)); break;
				case "executeCyCommandWithResults": executeCyCommandWithResults(arg(args, 0), arg(args, 1)); break;
				case "downloadFile": downloadFile(arg(args, 0), arg(args, 1)); break;
				case "registerSelectionListeners": registerSelectionListeners(arg(args, 0), arg(args, 1), arg(args, 2)); break;
				case "registerListeners": registerListeners(arg(args, 0), arg(args, 1)); break;
				case "clearListeners": clearListeners(); break;
				case RESULT_METHOD: {
					CompletableFuture<String> f = pendingEvals.remove(Long.parseLong(arg(args, 0)));
					if (f != null) f.complete(arg(args, 1));
					break;
				}
				default:
					callback.failure(404, "Unknown method "+method);
					return true;
			}
			callback.success("");
		} catch (Exception e) {
			logger.error("CyBrowser: error in cybrowser."+method+": "+e.getMessage());
			callback.failure(500, String.valueOf(e.getMessage()));
		}
		return true;
	}

	private static String arg(JsonArray args, int i) {
		if (i >= args.size()) return null;
		JsonElement e = args.get(i);
		return e == null || e.isJsonNull() ? null : e.getAsString();
	}

	/*
	 * Java -> JS
	 */

	/** Call the global function named callback, with an optional string argument */
	public void callJS(String callback, String arg) {
		if (callback == null) return;
		String js = "(function(){var f=window["+gson.toJson(callback)+"];"+
		            "if(typeof f==='function'){f("+(arg == null ? "" : gson.toJson(arg))+");}"+
		            "else{console.error('cybrowser: no callback function '+"+gson.toJson(callback)+");}})();";
		browser.executeJavaScript(js, "cybrowser://callback", 0);
	}

	/**
	 * Evaluate script in the page and return String(result), waiting for a promise
	 * if that's what the script returns.  Must not be called on the EDT, which runs
	 * Chromium's message loop.
	 */
	public String evaluate(String script) {
		if (SwingUtilities.isEventDispatchThread()) {
			logger.warn("CyBrowser: can't wait for a script result on the UI thread; running it without a result");
			browser.executeJavaScript(script, browser.getURL(), 0);
			return null;
		}

		long id = evalCount.incrementAndGet();
		CompletableFuture<String> result = new CompletableFuture<>();
		pendingEvals.put(id, result);
		String send = "function(v){window.cefQuery({request:JSON.stringify({method:'"+RESULT_METHOD+"',args:['"+id+"',v]})});}";
		String js = "(function(){var send="+send+";var r;"+
		            "try{r=(0,eval)("+gson.toJson(script)+");}catch(e){send('Error: '+e);return;}"+
		            "Promise.resolve(r).then(function(v){send(v===undefined||v===null?null:String(v));},"+
		            "function(e){send('Error: '+e);});})();";
		browser.executeJavaScript(js, "cybrowser://send", 0);
		try {
			return result.get(EVAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			logger.error("CyBrowser: no result from script after "+EVAL_TIMEOUT_SECONDS+" seconds");
			return null;
		} catch (Exception e) {
			logger.error("CyBrowser: error evaluating script: "+e.getMessage());
			return null;
		} finally {
			pendingEvals.remove(id);
		}
	}

	/*
	 * The window.cybrowser API
	 */

	// Hook to pick up console.log messages from javascript.  Chromium's console
	// messages also go to the log (see SwingPanel), so this is only used by pages
	// that call cybrowser.log directly.
	public void log(String text) {
		logger.info("cyBrowser: "+text);
	}

	public void executeCommand(String command, String callbackMethod) {
		TaskObserver observer = new CallbackObserver(callbackMethod);
		logger.info("CyBrowser: executing command: '"+command+"'");
		Runnable runnableTask = () ->  {
				try {
					TaskIterator commandTasks = commandTaskFactory.createTaskIterator(observer, command);
					taskManager.execute(commandTasks, observer);
				} catch (Exception e) {
					logger.error("CyBrowser: error processing command: "+e.getMessage());
				}
		};

		COMMAND_EXECUTOR.submit(runnableTask);
	}

	public void executeCyCommand(String command) {
		logger.info("Bridge: executing command: '"+command+"'");
		executeCommand(command, null);
	}

	public void executeCyCommandWithResults(String command, String callback) {
		logger.info("Bridge: executing command: '"+command+"' with results");
		executeCommand(command, callback);
	}

	public void cyLog(String message) {
		logger.info(message);
	}

	public void downloadFile(String href, String fileName) {
		Downloader.download(registrar, parent, href, fileName, true);
	}

	/**
	 * Register a listener for network-specific changes such as node and edge selection.
	 *
	 * Listener types:
	 *   * nodeSelection: node selection listener
	 *   * edgeSelection: edge selection listener
	 * window.cybrowser.registerSelectionListeners("nodeSelection,edgeSelection", "myNetwork", callback);
	 */
	public void registerSelectionListeners(String types, String network, String callback) {
		CyNetwork net = null;
		if (network != null)
			net = stringToModel.getNetwork(network);
		String[] typeArray = types.split(",");
		for (String type: typeArray) {
			JSListener listener = JSListenerFactory.createListener(registrar, this, type.trim(), net, callback);
			if (listener != null)
				listeners.add(listener);
		}
	}

	/**
	 * Register a listener for general Cytoscape changes.
	 *
	 * Listener types:
	 *   * currentNetwork: called when the current network changes
	 *   * currentNetworkView: called when the current network view changes
	 *   * networkLoaded: called when a new network is loaded
	 *   * sessionLoaded: called when a new session is loaded
	 */
	public void registerListeners(String types, String callback) {
		String[] typeArray = types.split(",");
		for (String type: typeArray) {
			JSListener listener = JSListenerFactory.createListener(registrar, this, type.trim(), callback);
			if (listener != null)
				listeners.add(listener);
		}
	}

	public void clearListeners() {
		for (JSListener l: listeners) {
			registrar.unregisterAllServices(l);
		}
		listeners.clear();
	}

	/** Called when the browser goes away */
	public void dispose() {
		clearListeners();
		for (CompletableFuture<String> f: pendingEvals.values())
			f.complete(null);
		pendingEvals.clear();
	}

	class CallbackObserver implements TaskObserver {
		String callbackMethod;

		public CallbackObserver(String callbackMethod) {
			this.callbackMethod = callbackMethod;
		}

		@Override
		public void allFinished(FinishStatus finishStatus) {
		}

		@Override
		public void taskFinished(ObservableTask task) {
			if (this.callbackMethod == null) return;
			JSONResult json = task.getResults(JSONResult.class);
			callJS(this.callbackMethod, json == null ? null : json.getJSON());
		}
	}
}
