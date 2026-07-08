import javax.swing.*;
import javax.tools.*;
import java.awt.*;
import java.io.*;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles and runs user-typed Java source entirely in memory:
 * no .java file, no .class file ever touches disk.
 *
 * See in-memory-java-compiler-tutorial.md for a step-by-step explanation.
 *
 * Requires a JDK (not a bare JRE) since it needs javax.tools.JavaCompiler.
 */
public class MemoryCompilerDemo extends JFrame {

    private final JTextArea sourceArea = new JTextArea();
    private final JTextArea outputArea = new JTextArea();
    private final JButton runButton = new JButton("Compile & Run");
    private final JLabel statusLabel = new JLabel("Ready.");

    public MemoryCompilerDemo() {
        super("In-Memory Java Compiler (Swing)");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(900, 650);
        setLocationRelativeTo(null);
        buildUI();
        sourceArea.setText(SAMPLE_SOURCE);
    }

    private void buildUI() {
        sourceArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        outputArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        outputArea.setEditable(false);
        outputArea.setBackground(new Color(30, 30, 30));
        outputArea.setForeground(new Color(220, 220, 220));

        JSplitPane split = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                labeled("Source (typed here, never written to disk)", sourceArea),
                labeled("Output", outputArea));
        split.setResizeWeight(0.55);

        JPanel top = new JPanel(new BorderLayout());
        top.add(runButton, BorderLayout.WEST);
        top.add(statusLabel, BorderLayout.CENTER);
        top.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        getContentPane().setLayout(new BorderLayout());
        getContentPane().add(top, BorderLayout.NORTH);
        getContentPane().add(split, BorderLayout.CENTER);

        runButton.addActionListener(e -> compileAndRun());
    }

    private JComponent labeled(String title, JComponent inner) {
        JPanel p = new JPanel(new BorderLayout());
        p.add(new JLabel(title), BorderLayout.NORTH);
        p.add(new JScrollPane(inner), BorderLayout.CENTER);
        return p;
    }

    private void compileAndRun() {
        runButton.setEnabled(false);
        statusLabel.setText("Compiling...");
        outputArea.setText("");

        String code = sourceArea.getText();

        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                return InMemoryCompiler.compileAndRun(code);
            }

            @Override
            protected void done() {
                try {
                    outputArea.setText(get());
                    statusLabel.setText("Done.");
                } catch (Exception ex) {
                    outputArea.setText("Internal error: " + ex);
                    statusLabel.setText("Failed.");
                } finally {
                    runButton.setEnabled(true);
                }
            }
        }.execute();
    }

    // ---------------------------------------------------------------
    // The actual in-memory compile + classload logic
    // ---------------------------------------------------------------
    static class InMemoryCompiler {

        static String compileAndRun(String sourceCode) {
            String className = extractPublicClassName(sourceCode);
            if (className == null) {
                return "Could not find a 'public class X' declaration in the source.";
            }

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                return "No system Java compiler available — you're running on a JRE, not a JDK.";
            }

            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            StandardJavaFileManager stdFileManager =
                    compiler.getStandardFileManager(diagnostics, null, null);
            InMemoryFileManager fileManager = new InMemoryFileManager(stdFileManager);

            InMemorySource source = new InMemorySource(className, sourceCode);

            JavaCompiler.CompilationTask task = compiler.getTask(
                    null, fileManager, diagnostics, null, null,
                    Collections.singletonList(source));

            boolean success = task.call();

            if (!success) {
                StringBuilder sb = new StringBuilder("Compilation failed:\n\n");
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    sb.append(d.getKind()).append(" line ").append(d.getLineNumber())
                      .append(": ").append(d.getMessage(null)).append('\n');
                }
                return sb.toString();
            }

            Map<String, byte[]> compiled = fileManager.getCompiledBytes();

            ByteArrayOutputStream capture = new ByteArrayOutputStream();
            PrintStream captureStream = new PrintStream(capture);
            PrintStream originalOut = System.out;
            PrintStream originalErr = System.err;
            System.setOut(captureStream);
            System.setErr(captureStream);

            try {
                InMemoryClassLoader loader =
                        new InMemoryClassLoader(compiled, InMemoryCompiler.class.getClassLoader());
                Class<?> clazz = loader.loadClass(className);
                Method main = clazz.getMethod("main", String[].class);
                main.invoke(null, new Object[]{ new String[0] });
            } catch (Exception e) {
                e.printStackTrace(captureStream);
            } finally {
                System.setOut(originalOut);
                System.setErr(originalErr);
            }

            String result = capture.toString();
            return result.isEmpty() ? "(compiled and ran successfully, no output)" : result;
        }

        private static String extractPublicClassName(String source) {
            Matcher m = Pattern.compile("public\\s+class\\s+(\\w+)").matcher(source);
            return m.find() ? m.group(1) : null;
        }
    }

    /** Source code, backed by a String instead of a file. */
    static class InMemorySource extends SimpleJavaFileObject {
        private final String code;

        InMemorySource(String className, String code) {
            super(URI.create("string:///" + className.replace('.', '/') + Kind.SOURCE.extension),
                  Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    /** Compiled .class output, backed by a ByteArrayOutputStream instead of a file. */
    static class InMemoryClassFile extends SimpleJavaFileObject {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        InMemoryClassFile(String className) {
            super(URI.create("bytes:///" + className.replace('.', '/') + Kind.CLASS.extension),
                  Kind.CLASS);
        }

        @Override
        public OutputStream openOutputStream() {
            return bytes;
        }

        byte[] getBytes() {
            return bytes.toByteArray();
        }
    }

    /** Redirects compiler output into InMemoryClassFile instances instead of disk files. */
    static class InMemoryFileManager extends ForwardingJavaFileManager<JavaFileManager> {
        private final Map<String, InMemoryClassFile> classFiles = new HashMap<>();

        InMemoryFileManager(JavaFileManager fileManager) {
            super(fileManager);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className,
                                                     JavaFileObject.Kind kind, FileObject sibling) {
            InMemoryClassFile file = new InMemoryClassFile(className);
            classFiles.put(className, file);
            return file;
        }

        Map<String, byte[]> getCompiledBytes() {
            Map<String, byte[]> result = new HashMap<>();
            for (Map.Entry<String, InMemoryClassFile> e : classFiles.entrySet()) {
                result.put(e.getKey(), e.getValue().getBytes());
            }
            return result;
        }
    }

    /** Defines classes directly from in-memory bytecode bytes, no disk lookup. */
    static class InMemoryClassLoader extends ClassLoader {
        private final Map<String, byte[]> classBytes;

        InMemoryClassLoader(Map<String, byte[]> classBytes, ClassLoader parent) {
            super(parent);
            this.classBytes = classBytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classBytes.get(name);
            if (bytes == null) {
                return super.findClass(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    private static final String SAMPLE_SOURCE =
            "public class Scratch {\n" +
            "    public static void main(String[] args) {\n" +
            "        System.out.println(\"Hello from a class that was never a file.\");\n" +
            "        int sum = 0;\n" +
            "        for (int i = 1; i <= 10; i++) sum += i;\n" +
            "        System.out.println(\"Sum 1..10 = \" + sum);\n" +
            "    }\n" +
            "}\n";

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new MemoryCompilerDemo().setVisible(true));
    }
}
