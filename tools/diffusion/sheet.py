import sys,glob,os
from PIL import Image
d=sys.argv[1]; out=sys.argv[2]
names=sorted(set(os.path.basename(f).split('_')[0] for f in glob.glob(d+'/*.ppm')))
rows=[]
for n in names:
    fs=sorted(glob.glob(f'{d}/{n}_*.ppm'))
    ims=[Image.open(f) for f in fs]
    w,h=ims[0].size; s=0.5
    row=Image.new('RGB',(int(w*s)*len(ims),int(h*s)))
    for i,im in enumerate(ims): row.paste(im.resize((int(w*s),int(h*s))),(i*int(w*s),0))
    rows.append(row)
W=max(r.width for r in rows); H=sum(r.height for r in rows)
sheet=Image.new('RGB',(W,H)); y=0
for r in rows: sheet.paste(r,(0,y)); y+=r.height
sheet.save(out,quality=85)
