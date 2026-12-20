import math, numpy as np
M=111320.0
def world_ray(R,nx,ny,th,tv):
    d=np.array([nx*th,ny*tv,-1.0]); w=R@d; return w/np.linalg.norm(w)
def ground_hit(r,h):
    if r[2]>=0: return None
    horiz=math.hypot(r[0],r[1]); dep=math.degrees(math.atan2(-r[2],horiz))
    if dep<3: return None
    t=h/-r[2]; e,n=r[0]*t,r[1]*t; return e,n,math.hypot(e,n),dep
def project(R,e,n,h,th,tv):
    v=np.array([e,n,-h]); d=R.T@v
    if d[2]>=-0.05: return None
    return (d[0]/-d[2])/th,(d[1]/-d[2])/tv
def rot_pitch_heading(pitch_down_deg, heading_deg):
    # phone portrait, camera looks along heading (0=N, 90=E), pitched down
    # base: camera looks north level: device x->E, y->Up, z->South
    base=np.array([[1,0,0],[0,0,-1],[0,1,0]],float)
    p=math.radians(pitch_down_deg)  # rotate about east axis (world x), nose down
    Rx=np.array([[1,0,0],[0,math.cos(-p),-math.sin(-p)],[0,math.sin(-p),math.cos(-p)]])
    hd=math.radians(heading_deg)    # clockwise from north about up axis
    Rz=np.array([[math.cos(-hd),-math.sin(-hd),0],[math.sin(-hd),math.cos(-hd),0],[0,0,1]])
    return Rz@Rx@base
th=math.tan(math.radians(25)); tv=math.tan(math.radians(33))
h=1.5
# 1) centre ray, 45deg down, heading north: should hit 1.5 m north
R=rot_pitch_heading(45,0); hit=ground_hit(world_ray(R,0,0,th,tv),h); print("45deg N:",[round(x,3) for x in hit],"expect e0 n1.5 r1.5 dep45")
# 2) heading east, 20 deg down: range = h/tan20
R=rot_pitch_heading(20,90); hit=ground_hit(world_ray(R,0,0,th,tv),h); print("20deg E:",[round(x,3) for x in hit],"expect e",round(h/math.tan(math.radians(20)),3),"n0")
# 3) tap right of centre while facing north -> east positive
R=rot_pitch_heading(30,0); hit=ground_hit(world_ray(R,0.5,0,th,tv),h); print("right tap east>0:",round(hit[0],3))
# 4) tap higher on screen -> farther away
a=ground_hit(world_ray(R,0,-0.3,th,tv),h)[2]; b=ground_hit(world_ray(R,0,0.0,th,tv),h)[2]; print("higher tap farther:",a<b)
# 5) round trip for random poses/taps
rng=np.random.default_rng(1); bad=0
for _ in range(500):
    R=rot_pitch_heading(rng.uniform(15,70),rng.uniform(0,360)); nx,ny=rng.uniform(-.9,.9),rng.uniform(-.9,.9)
    hit=ground_hit(world_ray(R,nx,ny,th,tv),h)
    if not hit: continue
    p=project(R,hit[0],hit[1],h,th,tv)
    if p is None or abs(p[0]-nx)>1e-9 or abs(p[1]-ny)>1e-9: bad+=1
print("round-trip failures:",bad)
# 6) height: wall at 10 m, 12 m tall, camera 1.5 m, facing north level-ish
R=rot_pitch_heading(-19,0)
base_dir=np.array([0,10,-1.5]); 
# find ny that hits base at 10 m by solving numerically
def find_ny(target_vec):
    best=None
    for ny in np.linspace(-1,1,20001):
        r=world_ray(R,0,ny,th,tv); 
        if best is None or np.linalg.norm(r-target_vec/np.linalg.norm(target_vec))<best[0]: best=(np.linalg.norm(r-target_vec/np.linalg.norm(target_vec)),ny)
    return best[1]
nb=find_ny(np.array([0,10,-1.5])); nt=find_ny(np.array([0,10,12-1.5]))
hb=ground_hit(world_ray(R,0,nb,th,tv),h); rt=world_ray(R,0,nt,th,tv)
height=h+hb[2]*rt[2]/math.hypot(rt[0],rt[1]); print("range %.2f height %.2f expect 10 / 12"%(hb[2],height))
# 7) errors: heading 4deg, gps 3m, pitch 1.5deg
def err(r,dep_deg,h,gps,hd):
    s=math.sin(math.radians(dep_deg)); re=math.hypot(h/(s*s)*math.radians(1.5),r*0.07); lat=r*math.radians(hd); return math.sqrt(gps**2+re**2+lat**2)
for r in (5,10,20,40):
    dep=math.degrees(math.atan2(1.5,r)); print("range %2d m  depression %.1f deg  err ±%.1f m"%(r,dep,err(r,dep,1.5,3,4)))
# 8) squareUp on a noisy rotated rectangle
def square_up(p,tol=15):
    n=len(p); sc=ss=0
    for i in range(n):
        a,b=p[i],p[(i+1)%n]; ang=math.atan2(b[1]-a[1],b[0]-a[0]); L=math.hypot(*(b-a)); sc+=L*math.cos(4*ang); ss+=L*math.sin(4*ang)
    th=math.atan2(ss,sc)/4; px=[];py=[];dx=[];dy=[];sn=0
    for i in range(n):
        a,b=p[i],p[(i+1)%n]; ang=math.atan2(b[1]-a[1],b[0]-a[0]); best=ang;bd=9
        for k in range(4):
            d=(ang-(th+k*math.pi/2)+math.pi)%(2*math.pi)-math.pi
            if abs(d)<bd: bd=abs(d); best=th+k*math.pi/2
        snap=bd<=math.radians(tol); u=best if snap else ang; sn+=snap
        px.append((a[0]+b[0])/2);py.append((a[1]+b[1])/2);dx.append(math.cos(u));dy.append(math.sin(u))
    if sn<3: return p
    out=[]
    for i in range(n):
        j=(i-1)%n; c=dx[j]*dy[i]-dy[j]*dx[i]
        if abs(c)<1e-3: out.append(p[i]); continue
        t=((px[i]-px[j])*dy[i]-(py[i]-py[j])*dx[i])/c; q=np.array([px[j]+t*dx[j],py[j]+t*dy[j]])
        out.append(p[i] if np.linalg.norm(q-p[i])>3 else q)
    return out
a=math.radians(25); rot=np.array([[math.cos(a),-math.sin(a)],[math.sin(a),math.cos(a)]])
rect=[np.array(v,float) for v in [(0,0),(20,0),(20,12),(0,12)]]
noisy=[rot@v+rng.normal(0,0.6,2) for v in rect]
sq=square_up(noisy)
def angles(p):
    n=len(p); o=[]
    for i in range(n):
        u=p[i-1]-p[i]; v=p[(i+1)%n]-p[i]; o.append(round(math.degrees(math.acos(np.dot(u,v)/np.linalg.norm(u)/np.linalg.norm(v))),1))
    return o
print("noisy angles",angles(noisy)," squared",angles(sq))
