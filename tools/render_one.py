import sys, os; sys.path.insert(0,"app")
import glfw, live2d, numpy as np
from OpenGL.GL import *
path, out = sys.argv[1], sys.argv[2]
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
w=glfw.create_window(480,720,"t",None,None); glfw.make_context_current(w)
live2d.init(); live2d.glInit(); m=live2d.Model(); m.LoadModelJson(path); m.Resize(480,720)
for _ in range(6):
    glClearColor(0,0,0,0); glClear(GL_COLOR_BUFFER_BIT); m.Update(); m.Draw()
d=glReadPixels(0,0,480,720,GL_RGBA,GL_UNSIGNED_BYTE)
np.save(out, np.frombuffer(d,np.uint8).reshape(720,480,4)[::-1].copy()); print("저장",out)
