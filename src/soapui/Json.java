package soapui;

import java.util.Map;

/**
 * Tiny JSON serializer used by the Postman exporter. Keeping this local means
 * the extension has no runtime dependencies beyond the Montoya API bundled
 * with Burp.
 */
final class Json
{
    private Json()
    {
    }

    static String write(Object value)
    {
        StringBuilder out = new StringBuilder();
        writeValue(value, out, 0);
        out.append('\n');
        return out.toString();
    }

    private static void writeValue(Object value, StringBuilder out, int indent)
    {
        if (value == null)
        {
            out.append("null");
        }
        else if (value instanceof String string)
        {
            writeString(string, out);
        }
        else if (value instanceof Number || value instanceof Boolean)
        {
            out.append(value);
        }
        else if (value instanceof Map<?, ?> map)
        {
            writeObject(map, out, indent);
        }
        else if (value instanceof Iterable<?> iterable)
        {
            writeArray(iterable, out, indent);
        }
        else
        {
            writeString(String.valueOf(value), out);
        }
    }

    private static void writeObject(Map<?, ?> map, StringBuilder out, int indent)
    {
        if (map.isEmpty())
        {
            out.append("{}");
            return;
        }

        out.append("{\n");
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet())
        {
            indent(out, indent + 1);
            writeString(String.valueOf(entry.getKey()), out);
            out.append(": ");
            writeValue(entry.getValue(), out, indent + 1);
            if (++index < map.size())
            {
                out.append(',');
            }
            out.append('\n');
        }
        indent(out, indent);
        out.append('}');
    }

    private static void writeArray(Iterable<?> values, StringBuilder out, int indent)
    {
        boolean any = false;
        StringBuilder body = new StringBuilder();
        for (Object value : values)
        {
            if (any)
            {
                body.append(",\n");
            }
            indent(body, indent + 1);
            writeValue(value, body, indent + 1);
            any = true;
        }

        if (!any)
        {
            out.append("[]");
            return;
        }

        out.append("[\n").append(body).append('\n');
        indent(out, indent);
        out.append(']');
    }

    private static void indent(StringBuilder out, int indent)
    {
        out.append("  ".repeat(Math.max(0, indent)));
    }

    private static void writeString(String value, StringBuilder out)
    {
        out.append('"');
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            switch (c)
            {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default ->
                {
                    if (c < 0x20)
                    {
                        out.append(String.format("\\u%04x", (int) c));
                    }
                    else
                    {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
