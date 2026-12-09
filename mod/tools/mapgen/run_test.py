import os, sys,time,pickle
sys.path.insert(0,'.')
import classfile,match
D=(os.environ.get('MAPGEN_DATA') or os.path.join(os.path.dirname(os.path.abspath(__file__)), 'data'))+r'\mm132'
t=time.time()
a=classfile.load(D+r'\c144.jar'); b=classfile.load(D+r'\c132.jar')
m=match.Matcher(a,b)
c,mem=m.run()
print(len(c),len(mem),time.time()-t)
pickle.dump((c,mem),open(D+r'\match.pkl','wb'))
