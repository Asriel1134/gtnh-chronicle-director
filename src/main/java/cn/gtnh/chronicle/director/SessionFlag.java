package cn.gtnh.chronicle.director;

import java.lang.reflect.Field;

/** Scoped in-memory boolean override; never writes the game's settings file. */
final class SessionFlag {
    private final Object settings;
    private final Field field;
    private boolean held, saved;
    SessionFlag(Object settings,Field field){this.settings=settings;this.field=field;}
    void acquire()throws IllegalAccessException{
        if(held)return;
        saved=field.getBoolean(settings);
        field.setBoolean(settings,false);
        held=true;
    }
    void release()throws IllegalAccessException{
        if(!held)return;
        field.setBoolean(settings,saved);
        held=false;
    }
}
