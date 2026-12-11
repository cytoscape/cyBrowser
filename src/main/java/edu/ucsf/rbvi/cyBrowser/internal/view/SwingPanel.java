package edu.ucsf.rbvi.cyBrowser.internal.view;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.File;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

import org.apache.log4j.Logger;
import org.cef.CefClient;
import org.cef.CefSettings;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.callback.CefBeforeDownloadCallback;
import org.cef.callback.CefCallback;
import org.cef.callback.CefContextMenuParams;
import org.cef.callback.CefDownloadItem;
import org.cef.callback.CefDownloadItemCallback;
import org.cef.callback.CefJSDialogCallback;
import org.cef.callback.CefMenuModel;
import org.cef.callback.CefMenuModel.MenuId;
import org.cef.callback.CefResourceReadCallback;
import org.cef.handler.CefContextMenuHandlerAdapter;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefDownloadHandlerAdapter;
import org.cef.handler.CefJSDialogHandler.JSDialogType;
import org.cef.handler.CefFocusHandler.FocusSource;
import org.cef.handler.CefFocusHandlerAdapter;
import org.cef.handler.CefJSDialogHandlerAdapter;
import org.cef.handler.CefLifeSpanHandlerAdapter;
import org.cef.handler.CefLoadHandler;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.handler.CefResourceHandler;
import org.cef.handler.CefResourceHandlerAdapter;
import org.cef.handler.CefResourceRequestHandler;
import org.cef.handler.CefResourceRequestHandlerAdapter;
import org.cef.misc.BoolRef;
import org.cef.misc.IntRef;
import org.cef.misc.StringRef;
import org.cef.network.CefRequest;
import org.cef.network.CefRequest.TransitionType;
import org.cef.network.CefResponse;
import org.cytoscape.application.CyUserLog;
import org.cytoscape.service.util.CyServiceRegistrar;
import org.cytoscape.util.swing.FileUtil;
import org.cytoscape.util.swing.IconManager;
import org.cytoscape.util.swing.OpenBrowser;

import edu.ucsf.rbvi.cyBrowser.internal.model.Bridge;
import edu.ucsf.rbvi.cyBrowser.internal.model.CefManager;
import edu.ucsf.rbvi.cyBrowser.internal.model.CyBrowser;
import edu.ucsf.rbvi.cyBrowser.internal.model.CyBrowserManager;

/**
 * A browser panel: an embedded (windowed) Chromium browser plus, for browser
 * windows, a URL bar, history buttons and a status bar.
 *
 * The Chromium side lives in a {@link Session} so that it can be handed from one
 * panel to another when a browser moves between a window and a CytoPanel.
 */
public class SwingPanel extends JPanel {

	// HTML passed to loadText() is served from here, which gives the page a real
	// (secure-context) origin and lets reload work
	static final String TEXT_URL_PREFIX = "http://cybrowser.localhost/";
	private static final AtomicInteger textCount = new AtomicInteger();

	private final JLabel lblStatus = new JLabel();

	private final JTextField txtURL = new JTextField();
	private final JProgressBar progressBar = new JProgressBar();
	private JButton btnBack = null;
	private JButton btnForward = null;

	private final CyServiceRegistrar registrar;
	private final CyBrowserManager manager;
	private SwingBrowser parent;
	private final boolean showURL;
	private final boolean showDebug;
	private String title = null;

	private Session session;

	// Until Chromium is ready (it may be downloading) we show a placeholder and
	// keep the latest requested load
	private JPanel placeholder = null;
	private JLabel placeholderLabel = null;
	private JProgressBar placeholderProgress = null;
	private CefManager.ProgressListener progressListener = null;
	private String pendingURL = null;
	private String pendingText = null;
	private boolean disposed = false;

	// Our ID
	private final String id;

	final static Logger logger = Logger.getLogger(CyUserLog.NAME);

	public SwingPanel(CyBrowserManager manager, String id, SwingBrowser parentDialog, SwingPanel reuse,
	                  boolean showURL, boolean showDebug) {
		super(new BorderLayout());
		this.manager = manager;
		this.id = id;
		this.registrar = manager.getRegistrar();
		this.showURL = showURL;
		this.showDebug = showDebug;
		parent = parentDialog;
		if (parent == null)
			setPreferredSize(new Dimension(200, 600));

		initComponents();

		if (reuse != null && reuse.session != null) {
			// Take over the browser from the other panel
			Session s = reuse.session;
			reuse.session = null;
			reuse.remove(s.ui);
			title = reuse.title;
			attachSession(s);
		} else {
			if (reuse != null) {
				// The other panel was still waiting for Chromium: take over its load
				pendingURL = reuse.pendingURL;
				pendingText = reuse.pendingText;
				reuse.dispose();
			}
			if (manager.getCefManager().isReady())
				attachSession(new Session(manager));
			else
				waitForEngine();
		}
	}

	/** Put the (new or taken over) browser in place.  On the EDT. */
	private void attachSession(Session s) {
		session = s;
		s.setOwner(this);
		if (placeholder != null) {
			remove(placeholder);
			placeholder = null;
		}
		add(s.ui, BorderLayout.CENTER);
		revalidate();
		repaint();

		if (showURL) {
			if (s.address != null && !s.address.startsWith(TEXT_URL_PREFIX))
				txtURL.setText(s.address);
			updateHistoryButtons(s.browser.canGoBack(), s.browser.canGoForward());
		}

		// Do what was asked for while we waited
		String text = pendingText, url = pendingURL;
		pendingText = null;
		pendingURL = null;
		if (text != null)
			loadText(text);
		else if (url != null)
			loadURL(url);
	}

	/** Show progress while Chromium is set up in the background, then attach it */
	private void waitForEngine() {
		CefManager cef = manager.getCefManager();
		showPlaceholder();
		progressListener = (status, percent) -> SwingUtilities.invokeLater(() -> {
			if (placeholderLabel == null) return;
			placeholderLabel.setText(status);
			placeholderProgress.setIndeterminate(percent < 0);
			if (percent >= 0) {
				placeholderProgress.setValue(Math.round(percent));
				placeholderProgress.setStringPainted(true);
			} else {
				placeholderProgress.setStringPainted(false);
			}
		});
		cef.addProgressListener(progressListener);

		cef.start().whenComplete((app, error) -> SwingUtilities.invokeLater(() -> engineReady(error)));
	}

	// The background setup finished (error is null on success).  On the EDT.
	private void engineReady(Throwable error) {
		if (progressListener != null) {
			manager.getCefManager().removeProgressListener(progressListener);
			progressListener = null;
		}
		if (disposed) return;
		if (error == null) {
			try {
				attachSession(new Session(manager));
				return;
			} catch (Exception e) {
				error = e;
			}
		}
		if (error instanceof java.util.concurrent.CompletionException && error.getCause() != null)
			error = error.getCause();
		showFailure(error.getMessage());
	}

	private void showPlaceholder() {
		if (placeholder != null)
			remove(placeholder);
		placeholder = new JPanel(new java.awt.GridBagLayout());
		JPanel box = new JPanel();
		box.setLayout(new javax.swing.BoxLayout(box, javax.swing.BoxLayout.Y_AXIS));
		placeholderLabel = new JLabel("Starting the browser engine");
		placeholderLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
		placeholderProgress = new JProgressBar(0, 100);
		placeholderProgress.setIndeterminate(true);
		placeholderProgress.setPreferredSize(new Dimension(300, 18));
		placeholderProgress.setMaximumSize(new Dimension(300, 18));
		placeholderProgress.setAlignmentX(Component.CENTER_ALIGNMENT);
		box.add(placeholderLabel);
		box.add(javax.swing.Box.createVerticalStrut(8));
		box.add(placeholderProgress);
		placeholder.add(box);
		add(placeholder, BorderLayout.CENTER);
		revalidate();
		repaint();
	}

	private void showFailure(String message) {
		if (placeholder != null)
			remove(placeholder);
		placeholderLabel = null;
		placeholderProgress = null;
		placeholder = new JPanel(new java.awt.GridBagLayout());
		JPanel box = new JPanel();
		box.setLayout(new javax.swing.BoxLayout(box, javax.swing.BoxLayout.Y_AXIS));
		JLabel label = new JLabel("<html><div style='width:320px;text-align:center'>"+
		                          escapeHtml(String.valueOf(message))+"</div></html>");
		label.setAlignmentX(Component.CENTER_ALIGNMENT);
		JButton retry = new JButton("Retry");
		retry.setAlignmentX(Component.CENTER_ALIGNMENT);
		retry.addActionListener(e -> waitForEngine());
		box.add(label);
		box.add(javax.swing.Box.createVerticalStrut(8));
		box.add(retry);
		placeholder.add(box);
		add(placeholder, BorderLayout.CENTER);
		revalidate();
		repaint();
	}

	private static String escapeHtml(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

	public String getURL() {
		if (session == null) return pendingURL == null ? "" : pendingURL;
		String address = session.address;
		if (address == null || address.startsWith(TEXT_URL_PREFIX))
			return "";
		return address;
	}

	/** True if this panel has loaded something */
	public boolean hasContent() {
		if (session == null)
			return pendingURL != null || pendingText != null;
		return session.loadedText != null || (session.address != null && !session.address.equals("about:blank"));
	}

	public String getId() {
		return id;
	}

	public String getTitle() {
		return title;
	}

	/**
	 * Run a script in the page and return the string value of its result.
	 * Blocks (off the EDT) until the script, or the promise it returns, finishes.
	 */
	public String execute(final String script) {
		if (session == null) {
			logger.warn("CyBrowser: the browser engine isn't ready yet; script not run");
			return null;
		}
		return session.bridge.evaluate(script);
	}

	public void loadText(final String text) {
		if (session == null) {
			pendingText = text;
			pendingURL = null;
			return;
		}
		session.loadedText = text;
		session.load(TEXT_URL_PREFIX+"page-"+textCount.incrementAndGet()+".html");
	}

	public void loadURL(final String urlToLoad) {
		if (session == null) {
			pendingURL = urlToLoad;
			pendingText = null;
			return;
		}
		session.loadedText = null;
		if (urlToLoad == null) {
			session.bridge.clearListeners();
			session.load("about:blank");
			return;
		}

		String tmp = toURL(urlToLoad);
		if (tmp == null)
			tmp = toURL("http://" + urlToLoad);
		if (tmp == null) {
			logger.error("CyBrowser: invalid URL '"+urlToLoad+"'");
			return;
		}
		session.load(tmp);
	}

	/** Close the browser.  Call when the panel is going away for good. */
	public void dispose() {
		disposed = true;
		pendingURL = null;
		pendingText = null;
		if (progressListener != null) {
			manager.getCefManager().removeProgressListener(progressListener);
			progressListener = null;
		}
		if (session == null) return;
		Session s = session;
		session = null;
		remove(s.ui);
		s.close();
	}

	private void initComponents() {
		if (showURL) {
			txtURL.addActionListener(e -> loadURL(txtURL.getText()));

			progressBar.setPreferredSize(new Dimension(150, 18));

			JPanel topBar = new JPanel(new BorderLayout(5, 0));
			topBar.setBorder(BorderFactory.createEmptyBorder(3, 5, 3, 5));
			{
				JPanel leftButtonPanel = new JPanel(new FlowLayout());
				btnBack = createHistoryButton(IconManager.ICON_ARROW_LEFT, -1);
				btnForward = createHistoryButton(IconManager.ICON_ARROW_RIGHT, 1);
				leftButtonPanel.add(btnBack);
				leftButtonPanel.add(btnForward);
				topBar.add(leftButtonPanel, BorderLayout.WEST);
			}
			topBar.add(txtURL, BorderLayout.CENTER);
			{
				JPanel rightButtonPanel = new JPanel(new FlowLayout());
				JButton btnGo = new JButton("Go");
				btnGo.addActionListener(e -> loadURL(txtURL.getText()));
				rightButtonPanel.add(btnGo);
				if (showDebug) {
					JButton btnBug = createBugButton();
					rightButtonPanel.add(btnBug);
				}
				JButton btnOpen = new JButton("Open");
				btnOpen.setToolTipText("Open in native browser");
				btnOpen.addActionListener(e -> openNativeBrowser(txtURL.getText()));
				rightButtonPanel.add(btnOpen);

				topBar.add(rightButtonPanel, BorderLayout.EAST);
			}

			JPanel statusBar = new JPanel(new BorderLayout(5, 0));
			statusBar.setBorder(BorderFactory.createEmptyBorder(3, 5, 3, 5));
			statusBar.add(lblStatus, BorderLayout.CENTER);
			statusBar.add(progressBar, BorderLayout.EAST);

			add(topBar, BorderLayout.NORTH);
			add(statusBar, BorderLayout.SOUTH);
		}
	}

	private JButton createBugButton() {
		JButton btn = new JButton(IconManager.ICON_BUG);
		btn.setFont(registrar.getService(IconManager.class).getIconFont(14.0f));
		btn.setToolTipText("Open developer tools");
		btn.addActionListener(e -> { if (session != null) session.browser.openDevTools(); });
		return btn;
	}

	private JButton createHistoryButton(String icon, int index) {
		JButton btn = new JButton(icon);
		btn.setFont(registrar.getService(IconManager.class).getIconFont(14.0f));
		btn.addActionListener(e -> {
			if (session == null) return;
			if (index < 0) session.browser.goBack();
			else session.browser.goForward();
		});
		btn.setEnabled(false);
		return btn;
	}

	private void updateHistoryButtons(boolean canGoBack, boolean canGoForward) {
		if (btnBack == null || btnForward == null)
			return;
		btnBack.setEnabled(canGoBack);
		btnForward.setEnabled(canGoForward);
	}

	private static String toURL(String str) {
		try {
			URI uri = new URI(str.trim());
			if (uri.getScheme() == null) return null;
			return uri.toURL().toExternalForm();
		} catch (Exception exception) {
			return null;
		}
	}

	/*
	 * Callbacks from the session, always on the EDT
	 */

	void onTitleChange(String newTitle) {
		// Chromium uses the URL as the title of pages without one
		if (newTitle == null || newTitle.startsWith(TEXT_URL_PREFIX) ||
		    newTitle.startsWith(TEXT_URL_PREFIX.substring("http://".length())))
			return;
		title = newTitle;
		if (parent != null)
			parent.setTitle(id, newTitle);
	}

	void onAddressChange(String url) {
		if (url.startsWith(TEXT_URL_PREFIX))
			url = "";
		txtURL.setText(url);
	}

	void onStatusMessage(String value) {
		lblStatus.setText(value);
	}

	void onLoadingStateChange(boolean isLoading, boolean canGoBack, boolean canGoForward) {
		progressBar.setIndeterminate(isLoading);
		updateHistoryButtons(canGoBack, canGoForward);
	}

	void onLoadError(String errorText, String failedUrl) {
		String alertText;
		if (failedUrl == null || failedUrl.startsWith(TEXT_URL_PREFIX))
			alertText = "Failed to load HTML text: "+errorText;
		else
			alertText = "Failed to load '"+failedUrl+"': "+errorText;
		JOptionPane.showMessageDialog(this, alertText, "Load failed", JOptionPane.ERROR_MESSAGE);
	}

	void onJSDialog(JSDialogType type, String message, String defaultPrompt, CefJSDialogCallback callback) {
		switch (type) {
			case JSDIALOGTYPE_ALERT:
				JOptionPane.showMessageDialog(this, message, "CyBrowser Alert", JOptionPane.INFORMATION_MESSAGE);
				callback.Continue(true, "");
				break;
			case JSDIALOGTYPE_CONFIRM: {
				int ok = JOptionPane.showConfirmDialog(this, message, "CyBrowser Confirmation", JOptionPane.YES_NO_OPTION);
				callback.Continue(ok == JOptionPane.YES_OPTION, "");
				break;
			}
			case JSDIALOGTYPE_PROMPT: {
				Object input = JOptionPane.showInputDialog(this, message, "CyBrowser", JOptionPane.QUESTION_MESSAGE,
				                                           null, null, defaultPrompt);
				callback.Continue(input != null, input == null ? "" : input.toString());
				break;
			}
		}
	}

	void onBeforeDownload(String suggestedName, CefBeforeDownloadCallback callback) {
		FileUtil fileUtil = registrar.getService(FileUtil.class);
		File file = fileUtil.getFile(SwingUtilities.getWindowAncestor(this), "Name of downloaded file",
		                             FileUtil.SAVE, null, suggestedName, null, new ArrayList<>());
		// Not continuing cancels the download
		if (file != null)
			callback.Continue(file.getAbsolutePath(), false);
	}

	/*
	 * Actions
	 */

	private void closeAction() {
		manager.closeBrowser(id);
	}

	private void copyToClipboard(String text) {
		Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
	}

	private void openNativeBrowser(String url) {
		OpenBrowser nativeBrowser = registrar.getService(OpenBrowser.class);
		nativeBrowser.openURL(url, false);
	}

	void openNewAction(String url, boolean openTab) {
		// Choose the right ID and title
		CyBrowser current = manager.getBrowser(this.id);
		String newTitle = current == null ? title : current.getTitle(this.id);
		if (newTitle != null)
			newTitle = newTitle + " "+manager.browserCount;

		String newId = id + " "+manager.browserCount;

		manager.browserCount++;

		CyBrowser browser;

		// Open the window or tab
		if (parent != null) {
			if (!openTab) {
				// Open a new window
				SwingBrowser sb = new SwingBrowser(manager, newId, newTitle, showDebug);
				sb.setVisible(true);
				browser = sb;
			} else {
				browser = parent;
				parent.addTab(newId, newTitle, showDebug);
			}
		} else {
			// Open a new tab
			browser = new ResultsPanelBrowser(manager, newId, newTitle);
			manager.registerCytoPanel((ResultsPanelBrowser)browser, true);
		}
		manager.addBrowser(browser, newId);

		// Load the url
		browser.loadURL(url);
	}

	void runCyCommandURL(String url) {
		String command = url.substring("cycmd:".length());
		// Chromium percent-encodes the URL; '+' is literal in commands
		command = URLDecoder.decode(command.replace("+", "%2B"), StandardCharsets.UTF_8);
		if (session != null)
			session.bridge.executeCommand(command, null);
	}

	/*
	 * Context menus.  We want:
	 *  1) Link context menu: open in native browser, copy link location,
	 *     open in new window/tab, download
	 *  2) Selected text context menu: copy
	 *  3) Other: back, forward, reload, close
	 * and, with debugging on, "Inspect" in all of them.  Editable fields keep
	 * Chromium's own cut/copy/paste menu.
	 */
	private static final int CMD_OPEN_NATIVE = MenuId.MENU_ID_USER_FIRST;
	private static final int CMD_COPY_LINK = MenuId.MENU_ID_USER_FIRST + 1;
	private static final int CMD_OPEN_WINDOW = MenuId.MENU_ID_USER_FIRST + 2;
	private static final int CMD_OPEN_TAB = MenuId.MENU_ID_USER_FIRST + 3;
	private static final int CMD_DOWNLOAD = MenuId.MENU_ID_USER_FIRST + 4;
	private static final int CMD_COPY = MenuId.MENU_ID_USER_FIRST + 5;
	private static final int CMD_RELOAD = MenuId.MENU_ID_USER_FIRST + 6;
	private static final int CMD_CLOSE = MenuId.MENU_ID_USER_FIRST + 7;
	private static final int CMD_INSPECT = MenuId.MENU_ID_USER_FIRST + 8;
	private static final int CMD_BACK = MenuId.MENU_ID_USER_FIRST + 9;
	private static final int CMD_FORWARD = MenuId.MENU_ID_USER_FIRST + 10;

	void buildContextMenu(CefBrowser browser, CefContextMenuParams params, CefMenuModel model) {
		if (params.isEditable()) {
			if (showDebug) addInspect(model);
			return;
		}
		model.clear();

		String link = params.getLinkUrl();
		String selection = params.getSelectionText();
		boolean haveLink = link != null && !link.isEmpty();
		boolean haveSelection = selection != null && !selection.isEmpty();

		if (haveLink) {
			model.addItem(CMD_OPEN_NATIVE, "Open link in native browser");
			model.addItem(CMD_COPY_LINK, "Copy link location");
			if (parent != null)
				model.addItem(CMD_OPEN_WINDOW, "Open in new window");
			model.addItem(CMD_OPEN_TAB, "Open in new tab");
			model.addItem(CMD_DOWNLOAD, "Download to file");
		}
		if (haveSelection) {
			if (haveLink) model.addSeparator();
			model.addItem(CMD_COPY, haveLink ? "Copy text" : "Copy");
		}
		if (!haveLink && !haveSelection) {
			model.addItem(CMD_BACK, "Back");
			model.setEnabled(CMD_BACK, browser.canGoBack());
			model.addItem(CMD_FORWARD, "Forward");
			model.setEnabled(CMD_FORWARD, browser.canGoForward());
			model.addItem(CMD_RELOAD, "Reload");
			model.addSeparator();
			model.addItem(CMD_CLOSE, "Close browser");
		}
		if (showDebug) addInspect(model);
	}

	private static void addInspect(CefMenuModel model) {
		model.addSeparator();
		model.addItem(CMD_INSPECT, "Inspect");
	}

	boolean onContextMenuCommand(CefBrowser browser, CefContextMenuParams params, int commandId) {
		final String link = params.getLinkUrl();
		final String selection = params.getSelectionText();
		Runnable action;
		if (commandId == CMD_OPEN_NATIVE) action = () -> openNativeBrowser(link);
		else if (commandId == CMD_COPY_LINK) action = () -> copyToClipboard(link);
		else if (commandId == CMD_OPEN_WINDOW) action = () -> openNewAction(link, false);
		else if (commandId == CMD_OPEN_TAB) action = () -> openNewAction(link, true);
		else if (commandId == CMD_DOWNLOAD) action = () -> browser.startDownload(link);
		else if (commandId == CMD_COPY) action = () -> copyToClipboard(selection);
		else if (commandId == CMD_RELOAD) action = () -> browser.reload();
		else if (commandId == CMD_CLOSE) action = this::closeAction;
		else if (commandId == CMD_INSPECT) action = () -> browser.openDevTools();
		else if (commandId == CMD_BACK) action = () -> browser.goBack();
		else if (commandId == CMD_FORWARD) action = () -> browser.goForward();
		else return false;
		// Don't do real work (dialogs, new browsers) inside Chromium's callback
		SwingUtilities.invokeLater(action);
		return true;
	}

	/**
	 * Everything Chromium-side for one browser.  Its handlers forward to the
	 * panel that currently owns it.
	 */
	static class Session {
		final CefClient client;
		final CefBrowser browser;
		final CefMessageRouter router;
		final Bridge bridge;
		final Component ui;

		volatile SwingPanel owner;
		volatile String address = null;
		volatile String loadedText = null;  // set when showing text rather than a URL

		Session(CyBrowserManager manager) {
			client = manager.getCefManager().createClient();
			router = CefMessageRouter.create();
			client.addMessageRouter(router);

			browser = client.createBrowser("about:blank", false, false);
			bridge = new Bridge(browser, manager.getRegistrar(), null);
			router.addHandler(bridge, true);
			ui = browser.getUIComponent();

			addHandlers();
		}

		void setOwner(SwingPanel panel) {
			owner = panel;
			bridge.setParent(panel.parent);
		}

		// Chromium creates the native browser only once its component is on screen,
		// and drops loads made before that: hold the latest one until it exists
		private boolean created = false;
		private String pendingURL = null;

		synchronized void load(String url) {
			if (created)
				browser.loadURL(url);
			else
				pendingURL = url;
		}

		private synchronized void browserCreated() {
			created = true;
			if (pendingURL != null) {
				browser.loadURL(pendingURL);
				pendingURL = null;
			}
		}

		void close() {
			bridge.dispose();
			browser.setCloseAllowed();
			browser.close(true);
			client.dispose();
		}

		// Run on the EDT, against the current owner
		private void withOwner(java.util.function.Consumer<SwingPanel> action) {
			SwingUtilities.invokeLater(() -> {
				SwingPanel p = owner;
				if (p != null && p.session == this)
					action.accept(p);
			});
		}

		/*
		 * Chromium calls these on its UI thread (the AppKit thread on macOS).  An
		 * exception thrown back into it is printed without a stack trace (if at all)
		 * and does no good, so each handler logs and swallows its own.
		 */
		static void guard(String where, Runnable r) {
			try {
				r.run();
			} catch (Throwable e) {
				logger.error("CyBrowser: error in "+where+": "+e, e);
			}
		}

		static <T> T guard(String where, T fallback, java.util.function.Supplier<T> s) {
			try {
				return s.get();
			} catch (Throwable e) {
				logger.error("CyBrowser: error in "+where+": "+e, e);
				return fallback;
			}
		}

		// True if JCEF's CefClient.onGotFocus is running on this thread
		private static boolean insideGotFocus() {
			return STACK_WALKER.walk(frames -> frames.anyMatch(f ->
				f.getMethodName().equals("onGotFocus") && f.getClassName().equals("org.cef.CefClient")));
		}
		private static final StackWalker STACK_WALKER = StackWalker.getInstance();

		private void addHandlers() {
			client.addDisplayHandler(new CefDisplayHandlerAdapter() {
				@Override
				public void onTitleChange(CefBrowser b, String title) {
					guard("onTitleChange", () -> withOwner(p -> p.onTitleChange(title)));
				}

				@Override
				public void onAddressChange(CefBrowser b, CefFrame frame, String url) {
					guard("onAddressChange", () -> {
						if (frame != null && !frame.isMain()) return;
						address = url;
						withOwner(p -> p.onAddressChange(url));
					});
				}

				@Override
				public void onStatusMessage(CefBrowser b, String value) {
					guard("onStatusMessage", () -> withOwner(p -> p.onStatusMessage(value)));
				}

				@Override
				public boolean onConsoleMessage(CefBrowser b, CefSettings.LogSeverity level,
				                                String message, String source, int line) {
					return guard("onConsoleMessage", true, () -> {
						String text = "cyBrowser: "+message;
						if (level == CefSettings.LogSeverity.LOGSEVERITY_ERROR || level == CefSettings.LogSeverity.LOGSEVERITY_FATAL)
							logger.error(text+" ("+source+":"+line+")");
						else if (level == CefSettings.LogSeverity.LOGSEVERITY_WARNING)
							logger.warn(text);
						else
							logger.info(text);
						return true;
					});
				}
			});

			client.addLoadHandler(new CefLoadHandlerAdapter() {
				@Override
				public void onLoadingStateChange(CefBrowser b, boolean isLoading, boolean canGoBack, boolean canGoForward) {
					guard("onLoadingStateChange",
					      () -> withOwner(p -> p.onLoadingStateChange(isLoading, canGoBack, canGoForward)));
				}

				@Override
				public void onLoadStart(CefBrowser b, CefFrame frame, TransitionType transitionType) {
					// A new page: drop the Cytoscape listeners the old one registered
					guard("onLoadStart", () -> {
						if (frame != null && frame.isMain())
							bridge.clearListeners();
					});
				}

				@Override
				public void onLoadEnd(CefBrowser b, CefFrame frame, int httpStatusCode) {
					guard("onLoadEnd", () -> {
						if (frame != null && frame.isMain())
							frame.executeJavaScript(Bridge.SHIM, "cybrowser://bridge", 0);
					});
				}

				@Override
				public void onLoadError(CefBrowser b, CefFrame frame, CefLoadHandler.ErrorCode errorCode,
				                        String errorText, String failedUrl) {
					guard("onLoadError", () -> {
						// ERR_ABORTED: a download, or the user navigated away
						if (frame == null || !frame.isMain() || errorCode == CefLoadHandler.ErrorCode.ERR_ABORTED)
							return;
						withOwner(p -> p.onLoadError(errorText, failedUrl));
					});
				}
			});

			client.addLifeSpanHandler(new CefLifeSpanHandlerAdapter() {
				@Override
				public void onAfterCreated(CefBrowser b) {
					guard("onAfterCreated", () -> {
						if (b == browser)  // not a DevTools window
							browserCreated();
					});
				}

				// target="_blank" links and window.open(): open a tab of our own
				@Override
				public boolean onBeforePopup(CefBrowser b, CefFrame frame, String targetUrl, String targetFrameName) {
					guard("onBeforePopup", () -> {
						if (targetUrl != null && targetUrl.startsWith("cycmd:"))
							withOwner(p -> p.runCyCommandURL(targetUrl));
						else if (targetUrl != null && !targetUrl.isEmpty())
							withOwner(p -> p.openNewAction(targetUrl, true));
					});
					return true;
				}
			});

			client.addRequestHandler(new CefRequestHandlerAdapter() {
				@Override
				public boolean onBeforeBrowse(CefBrowser b, CefFrame frame, CefRequest request,
				                              boolean userGesture, boolean isRedirect) {
					return guard("onBeforeBrowse", false, () -> {
						String url = request.getURL();
						if (url != null && url.startsWith("cycmd:")) {
							withOwner(p -> p.runCyCommandURL(url));
							return true; // cancel the navigation
						}
						return false;
					});
				}

				@Override
				public CefResourceRequestHandler getResourceRequestHandler(CefBrowser b, CefFrame frame,
				        CefRequest request, boolean isNavigation, boolean isDownload, String requestInitiator,
				        BoolRef disableDefaultHandling) {
					return guard("getResourceRequestHandler", null, () -> {
						String url = request.getURL();
						if (url == null || !url.startsWith(TEXT_URL_PREFIX))
							return null;
						return new CefResourceRequestHandlerAdapter() {
							@Override
							public CefResourceHandler getResourceHandler(CefBrowser b, CefFrame f, CefRequest r) {
								return guard("getResourceHandler", null, () -> {
									String text = loadedText;
									boolean isPage = text != null &&
									                 r.getURL().matches("\\Q"+TEXT_URL_PREFIX+"\\Epage-\\d+\\.html.*");
									return new StringResourceHandler(isPage ? 200 : 404, isPage ? text : "");
								});
							}
						};
					});
				}
			});

			client.addContextMenuHandler(new CefContextMenuHandlerAdapter() {
				@Override
				public void onBeforeContextMenu(CefBrowser b, CefFrame frame, CefContextMenuParams params,
				                                CefMenuModel model) {
					guard("onBeforeContextMenu", () -> {
						SwingPanel p = owner;
						if (p != null) p.buildContextMenu(b, params, model);
					});
				}

				@Override
				public boolean onContextMenuCommand(CefBrowser b, CefFrame frame, CefContextMenuParams params,
				                                    int commandId, int eventFlags) {
					return guard("onContextMenuCommand", false, () -> {
						SwingPanel p = owner;
						return p != null && p.onContextMenuCommand(b, params, commandId);
					});
				}
			});

			// JCEF's CefClient.onGotFocus() calls browser.setFocus(true), and on macOS
			// Chromium answers that with another OnGotFocus, so they recurse until the
			// AppKit thread's stack runs out (bare "Exception in thread "AppKit Thread""
			// messages).  The browser already has focus then, so refuse that request.
			client.addFocusHandler(new CefFocusHandlerAdapter() {
				@Override
				public boolean onSetFocus(CefBrowser b, FocusSource source) {
					return guard("onSetFocus", false, Session::insideGotFocus);
				}
			});

			client.addJSDialogHandler(new CefJSDialogHandlerAdapter() {
				@Override
				public boolean onJSDialog(CefBrowser b, String originUrl, JSDialogType dialogType,
				                          String messageText, String defaultPromptText,
				                          CefJSDialogCallback callback, BoolRef suppressMessage) {
					return guard("onJSDialog", false, () -> {
						SwingPanel p = owner;
						if (p == null) return false;
						// Show it after returning: the callback may be run later
						SwingUtilities.invokeLater(() -> p.onJSDialog(dialogType, messageText, defaultPromptText, callback));
						return true;
					});
				}
			});

			client.addDownloadHandler(new CefDownloadHandlerAdapter() {
				@Override
				public boolean onBeforeDownload(CefBrowser b, CefDownloadItem item, String suggestedName,
				                                CefBeforeDownloadCallback callback) {
					return guard("onBeforeDownload", false, () -> {
						SwingPanel p = owner;
						if (p == null) return false;
						SwingUtilities.invokeLater(() -> p.onBeforeDownload(suggestedName, callback));
						return true;
					});
				}

				@Override
				public void onDownloadUpdated(CefBrowser b, CefDownloadItem item, CefDownloadItemCallback callback) {
					guard("onDownloadUpdated", () -> {
						if (item.isComplete())
							logger.info("CyBrowser: downloaded "+item.getURL()+" to "+item.getFullPath());
						else if (item.isCanceled())
							logger.info("CyBrowser: download of "+item.getURL()+" canceled");
					});
				}
			});
		}
	}

	/** Serves a fixed string as an HTML response */
	static class StringResourceHandler extends CefResourceHandlerAdapter {
		private final int status;
		private final byte[] data;
		private int offset = 0;

		StringResourceHandler(int status, String body) {
			this.status = status;
			this.data = body.getBytes(StandardCharsets.UTF_8);
		}

		@Override
		public boolean open(CefRequest request, BoolRef handleRequest, CefCallback callback) {
			return Session.guard("open", false, () -> {
				handleRequest.set(true);
				return true;
			});
		}

		@Override
		public void getResponseHeaders(CefResponse response, IntRef responseLength, StringRef redirectUrl) {
			Session.guard("getResponseHeaders", () -> {
				response.setStatus(status);
				response.setStatusText(status == 200 ? "OK" : "Not Found");
				response.setMimeType("text/html");
				response.setHeaderByName("Content-Type", "text/html; charset=utf-8", true);
				responseLength.set(data.length);
			});
		}

		@Override
		public boolean read(byte[] dataOut, int bytesToRead, IntRef bytesRead, CefResourceReadCallback callback) {
			return Session.guard("read", false, () -> doRead(dataOut, bytesToRead, bytesRead));
		}

		private boolean doRead(byte[] dataOut, int bytesToRead, IntRef bytesRead) {
			if (offset >= data.length) {
				bytesRead.set(0);
				return false;
			}
			int n = Math.min(bytesToRead, data.length - offset);
			System.arraycopy(data, offset, dataOut, 0, n);
			offset += n;
			bytesRead.set(n);
			return true;
		}
	}
}
