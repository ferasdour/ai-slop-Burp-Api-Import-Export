package soapui;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Small reflection helper for Burp's internal (obfuscated) site-map tree
 * classes. The Montoya API does not expose the selected site-map node, so we
 * read it from the Swing tree that triggered the context menu.
 *
 * Methods and fields are looked up through the class hierarchy and made
 * accessible, because Burp's internal members are not always public.
 */
final class Reflect
{
    private Reflect()
    {
    }

    static Object call(Object target, String methodName)
    {
        if (target == null)
        {
            return null;
        }

        Class<?> type = target.getClass();
        while (type != null)
        {
            try
            {
                Method method = type.getDeclaredMethod(methodName);
                method.setAccessible(true);
                return method.invoke(target);
            }
            catch (NoSuchMethodException e)
            {
                type = type.getSuperclass();
            }
            catch (Throwable ignored)
            {
                return null;
            }
        }
        return null;
    }

    static Object field(Object target, String fieldName)
    {
        if (target == null)
        {
            return null;
        }

        Class<?> type = target.getClass();
        while (type != null)
        {
            try
            {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            }
            catch (NoSuchFieldException e)
            {
                type = type.getSuperclass();
            }
            catch (Throwable ignored)
            {
                return null;
            }
        }
        return null;
    }

    static String string(Object target, String methodName)
    {
        Object value = call(target, methodName);
        return value == null ? null : String.valueOf(value);
    }
}
